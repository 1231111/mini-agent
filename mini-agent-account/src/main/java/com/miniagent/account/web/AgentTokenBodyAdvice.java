package com.miniagent.account.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.lang.reflect.Type;

/** Binds every membership JSON mutation to the authenticated device, including new endpoints. */
@RestControllerAdvice(basePackages = "com.miniagent.account.web")
public class AgentTokenBodyAdvice extends RequestBodyAdviceAdapter {
    private final ObjectMapper mapper;

    public AgentTokenBodyAdvice(ObjectMapper mapper) { this.mapper = mapper; }

    @Override
    public boolean supports(MethodParameter parameter, Type type,
                            Class<? extends HttpMessageConverter<?>> converter) { return true; }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage input, MethodParameter parameter,
                                Type type, Class<? extends HttpMessageConverter<?>> converter) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes servlet) {
            HttpServletRequest request = servlet.getRequest();
            Object identity = request.getAttribute(InternalKeyFilter.ATTR_AGENT_USER_ID);
            if (identity instanceof Long userId) {
                JsonNode supplied = mapper.valueToTree(body).get("userId");
                if (supplied == null || !supplied.isIntegralNumber()
                        || !supplied.canConvertToLong() || supplied.longValue() != userId) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请求的用户与令牌不匹配");
                }
            }
        }
        return body;
    }

    @Override
    public Object handleEmptyBody(Object body, HttpInputMessage input, MethodParameter parameter,
                                  Type type, Class<? extends HttpMessageConverter<?>> converter) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes servlet
                && servlet.getRequest().getAttribute(InternalKeyFilter.ATTR_AGENT_USER_ID) != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "客户机请求必须包含绑定的 userId");
        }
        return body;
    }
}
