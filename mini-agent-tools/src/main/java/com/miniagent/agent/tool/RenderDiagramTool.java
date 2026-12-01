package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.tool.impl.RenderDiagramParams;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParserFactory;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Static SVG publication through prepared effects. Mermaid and raster rendering
 * stay unavailable until a trusted isolated renderer is integrated. This tool
 * never starts a host process, loads a source path, or writes intermediate files.
 */
@Component
public class RenderDiagramTool {
    static final int MAX_SOURCE_CHARS = 80_000;
    private static final int MAX_ELEMENTS = 10_000;
    private static final int MAX_DEPTH = 64;
    private static final double MAX_DIMENSION = 32_768d;
    private static final double MAX_COORDINATE = 1_000_000d;
    private static final double MAX_AREA = 64_000_000d;
    private static final double MAX_ASPECT_RATIO = 1_000d;
    private static final String SVG_NS = "http://www.w3.org/2000/svg";
    private static final String XLINK_NS = "http://www.w3.org/1999/xlink";
    private static final Set<String> STATIC_ELEMENTS = Set.of(
            "svg", "g", "defs", "title", "desc", "path", "rect", "circle", "ellipse", "line",
            "polyline", "polygon", "text", "tspan", "linearGradient", "radialGradient", "stop", "style");
    private static final Set<String> STATIC_ATTRIBUTES = Set.of(
            "id", "class", "x", "y", "x1", "y1", "x2", "y2", "cx", "cy", "r", "rx", "ry",
            "width", "height", "viewBox", "preserveAspectRatio", "version", "fill", "fill-opacity",
            "fill-rule", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin", "stroke-miterlimit",
            "stroke-dasharray", "stroke-dashoffset", "stroke-opacity", "opacity", "transform", "d", "points",
            "font-family", "font-size", "font-weight", "font-style", "text-anchor", "dominant-baseline",
            "alignment-baseline", "dx", "dy", "rotate", "textLength", "lengthAdjust", "display", "visibility",
            "overflow", "vector-effect", "paint-order", "shape-rendering", "text-rendering", "color",
            "gradientUnits", "gradientTransform", "spreadMethod", "offset", "stop-color", "stop-opacity", "fx", "fy", "fr", "style");
    private static final Set<String> STATIC_CSS_PROPERTIES = Set.of(
            "fill", "fill-opacity", "fill-rule", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin",
            "stroke-miterlimit", "stroke-dasharray", "stroke-dashoffset", "stroke-opacity", "opacity", "color",
            "font-family", "font-size", "font-weight", "font-style", "font-variant", "text-anchor", "text-decoration",
            "dominant-baseline", "alignment-baseline", "letter-spacing", "word-spacing", "white-space", "display",
            "visibility", "overflow", "vector-effect", "paint-order", "shape-rendering", "text-rendering",
            "stop-color", "stop-opacity", "stroke-alignment");
    private static final Pattern CSS_RULE = Pattern.compile("([^{}]+)\\{([^{}]*)}");
    private static final Pattern CSS_FUNCTION = Pattern.compile("([a-zA-Z_-][a-zA-Z0-9_-]*)\\s*\\(");
    private static final Pattern URL_FUNCTION = Pattern.compile("(?i)url\\s*\\(");
    private static final Pattern INTERNAL_URL = Pattern.compile("url\\(\\s*#([A-Za-z_][A-Za-z0-9_.:-]*)\\s*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SVG_ROOT_TAG = Pattern.compile("<svg\\b[^>]*>");
    private static final Pattern VIEW_BOX_ATTR = Pattern.compile(
            "viewBox\\s*=\\s*(['\"])\\s*([-\\d.]+)[\\s,]+([-\\d.]+)[\\s,]+([-\\d.]+)[\\s,]+([-\\d.]+)\\s*\\1");
    private static final Pattern WIDTH_ATTR = Pattern.compile("\\swidth\\s*=\\s*(['\"])(.*?)\\1");
    private static final Pattern HEIGHT_ATTR = Pattern.compile("\\sheight\\s*=\\s*(['\"])(.*?)\\1");

    private final ToolRegistry toolRegistry;

    public RenderDiagramTool(ToolRegistry toolRegistry) { this.toolRegistry = toolRegistry; }

    @PostConstruct
    public void register() {
        toolRegistry.registerPreparedEffect("render_diagram",
                "保存内联静态 SVG 图表，默认 diagram.svg。source 直接填写 <svg>…</svg>，path 使用 .svg。"
                        + "支持有界静态图形、文字、样式和无引用链的渐变；不支持 source 文件路径、脚本、外部资源、动画、use 或复杂资源展开。"
                        + "SVG 正尺寸仅支持 px/pt/pc/mm/cm/in 或不超过100%的百分比；边长最多32768、面积最多6400万、宽高比最多1000。"
                        + "Mermaid 与 PNG 渲染需要已验收的隔离后端，当前不可用。",
                RenderDiagramParams.class, this::prepare);
    }

    private PreparedEffectAction prepare(RenderDiagramParams params, EffectExecutionContext context) {
        if (context.required()) return reject(context, ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                "严格文件安全模式缺少受支持的句柄相对写入后端，已在图表准备前拒绝");
        if (params == null || params.getSource() == null || params.getSource().isBlank())
            return reject(context, ToolErrorCode.INVALID_ARGUMENT, "source 不能为空");
        String path = params.getPath() == null || params.getPath().isBlank() ? "diagram.svg" : params.getPath().trim();
        if (!path.toLowerCase(Locale.ROOT).endsWith(".svg"))
            return reject(context, ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                    "位图渲染需要已验收的隔离后端，当前仅支持静态 SVG 输出");
        String source = params.getSource().trim();
        if (looksLikeMermaid(source)) return reject(context, ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                "Mermaid 渲染需要已验收的隔离后端，当前不可用");
        if (!source.startsWith("<")) return reject(context, ToolErrorCode.INVALID_ARGUMENT,
                "source 必须是内联静态 SVG；当前不支持 source 文件路径");
        return PreparedDocumentEffectSupport.prepare(context, path, false,
                original -> renderStaticSvg(source));
    }

    private static PreparedEffectAction reject(EffectExecutionContext context, ToolErrorCode code, String message) {
        return PreparedEffectAction.reject(context.observer(), ToolResult.failure(code, message, false));
    }

    /** Validate and freeze in memory before any target mutation is admitted. */
    static byte[] renderStaticSvg(String source) throws Exception {
        DocumentResourceBudget.requireActive();
        if (source == null || source.isBlank() || source.length() > MAX_SOURCE_CHARS)
            throw new IllegalArgumentException("SVG source 为空或超过 " + MAX_SOURCE_CHARS + " 字符上限");
        SAXParserFactory factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setXIncludeAware(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        var parser = factory.newSAXParser();
        parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        parser.parse(new InputSource(new StringReader(source)), new StaticSvgHandler());
        String pinned = pinSvgSize(source);
        // The small compatibility rewrite must not publish malformed XML when
        // an unusual attribute spelling does not fit its supported pattern.
        if (!pinned.equals(source)) parser.parse(new InputSource(new StringReader(pinned)), new StaticSvgHandler());
        byte[] result = pinned.getBytes(StandardCharsets.UTF_8);
        return DocumentResourceBudget.serialize(output -> output.write(result));
    }

    static boolean looksLikeMermaid(String source) {
        if (source == null) return false;
        String text = source.trim();
        return text.startsWith("flowchart") || text.startsWith("graph ")
                || text.startsWith("sequenceDiagram") || text.startsWith("classDiagram")
                || text.startsWith("erDiagram") || text.startsWith("stateDiagram")
                || text.startsWith("gantt") || text.startsWith("pie")
                || text.startsWith("mindmap") || text.startsWith("timeline")
                || text.contains("\n    ") && text.contains("-->");
    }

    /** Give percent-width SVGs intrinsic dimensions without changing explicit pixel sizes. */
    static String pinSvgSize(String svg) {
        if (svg == null) return null;
        Matcher root = SVG_ROOT_TAG.matcher(svg);
        if (!root.find()) return svg;
        String tag = root.group();
        Matcher width = WIDTH_ATTR.matcher(tag);
        if (width.find() && !width.group(2).trim().endsWith("%")) return svg;
        Matcher viewBox = VIEW_BOX_ATTR.matcher(tag);
        if (!viewBox.find()) return svg;
        String widthValue = viewBox.group(4);
        String heightValue = viewBox.group(5);
        if (!positive(widthValue) || !positive(heightValue)) return svg;
        String cleaned = HEIGHT_ATTR.matcher(WIDTH_ATTR.matcher(tag).replaceFirst("")).replaceFirst("");
        String pinned = cleaned.replaceFirst("<svg", "<svg width=\"" + widthValue + "\" height=\"" + heightValue + "\"");
        return svg.substring(0, root.start()) + pinned + svg.substring(root.end());
    }

    private static boolean positive(String number) {
        try { double value = Double.parseDouble(number); return Double.isFinite(value) && value > 0; }
        catch (NumberFormatException invalid) { return false; }
    }

    private static void validateCss(String css, boolean stylesheet) throws SAXException {
        if (css.indexOf('\\') >= 0 || css.indexOf('@') >= 0 || css.contains("/*") || css.contains("*/")
                || css.indexOf('<') >= 0 || URL_FUNCTION.matcher(css).find())
            throw new SAXException("SVG CSS 不能包含资源、转义或导入");
        if (!stylesheet) { validateDeclarations(css); return; }
        Matcher rules = CSS_RULE.matcher(css);
        int end = 0;
        while (rules.find()) {
            if (!css.substring(end, rules.start()).isBlank()
                    || !rules.group(1).trim().matches("[A-Za-z0-9_.,#\\s>*:+\\[\\]=()\"'|\\-]+"))
                throw new SAXException("SVG CSS 规则无效");
            validateDeclarations(rules.group(2));
            end = rules.end();
        }
        if (!css.substring(end).isBlank()) throw new SAXException("SVG CSS 规则无效");
    }

    private static void validateDeclarations(String declarations) throws SAXException {
        for (String declaration : declarations.split(";")) {
            DocumentResourceBudget.requireActive();
            if (declaration.isBlank()) continue;
            int colon = declaration.indexOf(':');
            if (colon < 1) throw new SAXException("SVG CSS 声明无效");
            String property = declaration.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = declaration.substring(colon + 1).trim();
            if (!STATIC_CSS_PROPERTIES.contains(property) || value.isEmpty()
                    || !value.matches("[\\p{L}0-9_#%,.() /+\\-\"']+"))
                throw new SAXException("SVG CSS 属性或值不在静态允许范围");
            Matcher functions = CSS_FUNCTION.matcher(value);
            while (functions.find()) {
                if (!Set.of("rgb", "rgba", "hsl", "hsla").contains(functions.group(1).toLowerCase(Locale.ROOT)))
                    throw new SAXException("SVG CSS 函数不在静态允许范围");
            }
        }
    }

    private static final class StaticSvgHandler extends DefaultHandler {
        private int elements;
        private int depth;
        private int styleDepth;
        private int gradientDepth;
        private StringBuilder css;
        private final Map<String, String> identifiers = new HashMap<>();
        private final List<String> gradients = new ArrayList<>();

        @Override public void startPrefixMapping(String prefix, String uri) throws SAXException {
            if (!SVG_NS.equals(uri) && !XLINK_NS.equals(uri)) throw new SAXException("不允许外部 SVG 命名空间");
        }
        @Override public void processingInstruction(String target, String data) throws SAXException {
            throw new SAXException("SVG 不允许处理指令或外部样式表");
        }
        @Override public void startElement(String uri, String localName, String qName, Attributes attributes) throws SAXException {
            DocumentResourceBudget.requireActive();
            if (++elements > MAX_ELEMENTS || ++depth > MAX_DEPTH) throw new SAXException("SVG 超过元素或嵌套预算");
            if (depth == 1 && !"svg".equals(localName)) throw new SAXException("SVG 根元素无效");
            if (!(uri == null || uri.isEmpty() || SVG_NS.equals(uri)) || !STATIC_ELEMENTS.contains(localName))
                throw new SAXException("SVG 元素不在静态允许范围");
            if (styleDepth != 0) throw new SAXException("SVG style 只能包含文本");
            if (gradientDepth != 0 && !"stop".equals(localName))
                throw new SAXException("SVG 渐变只支持终端 stop，不支持资源链");
            if ("linearGradient".equals(localName) || "radialGradient".equals(localName)) gradientDepth = depth;
            if ("style".equals(localName)) { styleDepth = depth; css = new StringBuilder(); }
            validateBounds(attributes);
            for (int index = 0; index < attributes.getLength(); index++) {
                String attribute = attributes.getLocalName(index);
                String attributeUri = attributes.getURI(index);
                String value = attributes.getValue(index);
                if (value.indexOf('\\') >= 0 || value.indexOf('@') >= 0 || value.contains("/*") || value.contains("*/"))
                    throw new SAXException("SVG 属性不能包含资源转义或导入");
                if (XMLConstants.XML_NS_URI.equals(attributeUri) && "space".equals(attribute)) continue;
                if (!(attributeUri == null || attributeUri.isEmpty())
                        || !STATIC_ATTRIBUTES.contains(attribute) || attribute.toLowerCase(Locale.ROOT).startsWith("on"))
                    throw new SAXException("SVG 属性不在静态允许范围");
                if ("id".equals(attribute) && identifiers.putIfAbsent(value, localName) != null)
                    throw new SAXException("SVG id 必须唯一");
                if ("style".equals(attribute)) validateCss(value, false);
                else if (URL_FUNCTION.matcher(value).find()) {
                    Matcher internal = INTERNAL_URL.matcher(value.trim());
                    if (gradientDepth != 0 || !("fill".equals(attribute) || "stroke".equals(attribute)) || !internal.matches())
                        throw new SAXException("SVG 只允许图形 fill/stroke 引用终端渐变");
                    gradients.add(internal.group(1));
                }
            }
        }

        private static void validateBounds(Attributes attributes) throws SAXException {
            String width = attribute(attributes, "width");
            String height = attribute(attributes, "height");
            double absoluteWidth = width == null ? -1 : validateDimension(width, "width");
            double absoluteHeight = height == null ? -1 : validateDimension(height, "height");
            if (absoluteWidth > 0 && absoluteHeight > 0) requireAreaAndRatio(absoluteWidth, absoluteHeight);
            String viewBox = attribute(attributes, "viewBox");
            if (viewBox == null) return;
            String[] values = viewBox.trim().split("[\\s,]+");
            if (values.length != 4) throw new SAXException("SVG viewBox 必须有四个数值");
            double x = number(values[0], "viewBox x");
            double y = number(values[1], "viewBox y");
            double w = number(values[2], "viewBox width");
            double h = number(values[3], "viewBox height");
            if (w <= 0 || h <= 0 || w > MAX_DIMENSION || h > MAX_DIMENSION
                    || Math.abs(x) > MAX_COORDINATE || Math.abs(y) > MAX_COORDINATE)
                throw new SAXException("SVG viewBox 超过正尺寸、坐标或面积上限");
            requireAreaAndRatio(w, h);
        }

        private static void requireAreaAndRatio(double width, double height) throws SAXException {
            if (width * height > MAX_AREA || width / height > MAX_ASPECT_RATIO || height / width > MAX_ASPECT_RATIO)
                throw new SAXException("SVG 超过面积或宽高比上限");
        }

        private static String attribute(Attributes attributes, String name) {
            for (int i = 0; i < attributes.getLength(); i++) {
                if (name.equals(attributes.getLocalName(i))) return attributes.getValue(i);
            }
            return null;
        }

        private static double validateDimension(String raw, String name) throws SAXException {
            String value = raw.trim().toLowerCase(Locale.ROOT);
            if (value.endsWith("%")) {
                double percent = number(value.substring(0, value.length() - 1), name);
                if (percent <= 0 || percent > 100)
                    throw new SAXException("SVG " + name + " 百分比无效");
                return -1;
            }
            String unit = value.replaceFirst("^[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)", "");
            double parsed = number(value.substring(0, value.length() - unit.length()), name);
            double scale = switch (unit) {
                case "", "px" -> 1d;
                case "pt" -> 96d / 72d;
                case "pc" -> 16d;
                case "mm" -> 96d / 25.4d;
                case "cm" -> 96d / 2.54d;
                case "in" -> 96d;
                default -> throw new SAXException("SVG " + name + " 单位不在允许范围");
            };
            if (parsed <= 0 || parsed * scale > MAX_DIMENSION) throw new SAXException("SVG " + name + " 超过尺寸上限");
            return parsed * scale;
        }

        private static double number(String raw, String name) throws SAXException {
            try {
                double parsed = Double.parseDouble(raw);
                if (!Double.isFinite(parsed)) throw new NumberFormatException();
                return parsed;
            } catch (NumberFormatException invalid) {
                throw new SAXException("SVG " + name + " 数值无效");
            }
        }
        @Override public void characters(char[] characters, int start, int length) {
            DocumentResourceBudget.requireActive();
            if (styleDepth != 0) css.append(characters, start, length);
        }
        @Override public void endElement(String uri, String localName, String qName) throws SAXException {
            DocumentResourceBudget.requireActive();
            if (styleDepth == depth) { validateCss(css.toString(), true); styleDepth = 0; css = null; }
            if (gradientDepth == depth) gradientDepth = 0;
            depth--;
        }
        @Override public void endDocument() throws SAXException {
            for (String gradient : gradients) {
                String type = identifiers.get(gradient);
                if (!("linearGradient".equals(type) || "radialGradient".equals(type)))
                    throw new SAXException("SVG 资源引用必须指向唯一终端渐变");
            }
        }
        @Override public void fatalError(org.xml.sax.SAXParseException error) throws SAXException { throw error; }
    }
}
