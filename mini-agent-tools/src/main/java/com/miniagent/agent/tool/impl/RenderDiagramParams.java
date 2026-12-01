package com.miniagent.agent.tool.impl;

import com.miniagent.agent.tool.ToolParamSchema;
import com.miniagent.agent.tool.ToolParams;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * render_diagram 工具参数。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class RenderDiagramParams extends ToolParams {

    @ToolParamSchema(description = "内联有界静态 SVG：图形、文字、样式及无引用链渐变；不支持 use、复杂资源展开和 source 文件路径；Mermaid 渲染尚缺受控隔离后端", required = true)
    private String source;

    @ToolParamSchema(description = "SVG 输出路径，如 architecture.svg；默认 diagram.svg",
            defaultValue = "diagram.svg")
    private String path;

    /**
     * Retained for request compatibility. Raster rendering is unavailable until
     * a trusted isolated renderer is integrated; this field does not enable it.
     */
    @ToolParamSchema(description = "兼容旧请求的位图缩放参数；当前仅支持 SVG，此参数不生效",
            defaultValue = "3")
    private Integer scale;
}
