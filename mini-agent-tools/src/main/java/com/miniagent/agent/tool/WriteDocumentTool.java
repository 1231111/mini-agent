package com.miniagent.agent.tool;

import com.miniagent.agent.tool.impl.*;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 统一文档写入工具：根据文件扩展名自动选择处理方式
 * 支持：Word(.docx)、PowerPoint(.pptx)、Excel(.xlsx)、Markdown(.md)、HTML(.html)、纯文本(.txt)
 */
@Component
public class WriteDocumentTool {

    @Autowired
    private ToolRegistry toolRegistry;

    @Autowired
    private WriteDocxTool writeDocxTool;

    @Autowired
    private WritePptxTool writePptxTool;

    @Autowired
    private WriteXlsxTool writeXlsxTool;

    @Autowired
    private HtmlToDocxTool htmlToDocxTool;

    @PostConstruct
    public void register() {
        toolRegistry.registerPreparedEffect(
                "write_document",
                "生成文档的首选工具：按目标文件扩展名自动选择处理方式，一次调用即可产出 Word / PPT / Excel / Markdown / HTML / 纯文本。\n" +
                "支持格式：.docx（标题、段落、列表、粗体斜体）、.pptx（幻灯片、标题、内容、备注）、\n" +
                ".xlsx（表头、数据行）、.md、.html、.txt。\n\n" +
                "什么时候用别的工具（只有这两种例外）：\n" +
                "- 需要 Word 页眉页脚 → 用 write_docx（本工具固定不加页眉页脚）\n" +
                "- 需要自定义工作表名、或关闭列宽自适应 → 用 write_xlsx\n" +
                "除此之外一律用本工具：Word / PPT / Excel / Markdown / HTML / 纯文本都由本工具一处产出，\n" +
                "不要去找别的写文档工具。\n\n" +
                "版式与样式：\n" +
                "- content 里写 HTML 标签、且目标为 .docx 时，会自动走 HTML 保版式转换；要精确控制版式就把 content 写成 HTML。\n" +
                "- 可选参数：style=default/minimal/business/academic，fontFamily、fontSize、titleFontSize、\n" +
                "  textColor、titleColor、alignment、lineSpacing、justify（仅 .docx 生效）。\n" +
                "- .pptx 可传 slideSize=wide/standard；.xlsx 可传 headers 指定表头行。\n\n" +
                "示例：\n" +
                "- Word 报告：path=\"report.docx\", content=\"# 报告标题\\n\\n正文...\"\n" +
                "- PPT：path=\"slides.pptx\", content=\"[{\\\"title\\\":\\\"标题\\\",\\\"content\\\":\\\"要点\\\"}]\"\n" +
                "- Excel：path=\"data.xlsx\", content=\"[[\\\"列1\\\",\\\"列2\\\"],[\\\"值1\\\",\\\"值2\\\"]]\"\n" +
                "- Markdown：path=\"doc.md\", content=\"# 标题\\n\\n正文\"",
                WriteDocumentParams.class,
                (params, context) -> PreparedDocumentEffectSupport.prepare(context, params.getPath(), false,
                        original -> renderBytes(params))
        );
    }

    /** Render once during preparation; publication belongs exclusively to the prepared effect. */
    byte[] renderBytes(WriteDocumentParams params) throws Exception {
        DocumentResourceBudget.requireText(params.getContent(), "document content");
        DocumentResourceBudget.requireText(params.getTitle(), "title");
        DocumentResourceBudget.requireText(params.getAuthor(), "author");
        DocumentResourceBudget.requireText(params.getHeaders(), "headers");
        String format = params.getFormatOrDefault();
        return switch (format) {
            case "docx" -> writeDocx(params);
            case "pptx" -> writePptx(params);
            case "xlsx" -> writeXlsx(params);
            case "html", "md", "markdown", "txt" -> renderText(params.getContent());
            default -> throw new IllegalArgumentException("不支持的格式: " + format
                    + "。支持的格式: docx/pptx/xlsx/md/html/txt");
        };
    }

    /**
     * 写入Word文档
     */
    private byte[] writeDocx(WriteDocumentParams params) throws Exception {
        WriteDocxParams docxParams = new WriteDocxParams();
        docxParams.setPath(params.getPath());
        docxParams.setTitle(params.getTitle());
        docxParams.setContent(params.getContent());
        docxParams.setAuthor(params.getAuthor());
        docxParams.setAddHeaderFooter(false);
        docxParams.setStyle(params.getStyle());
        docxParams.setFontFamily(params.getFontFamily());
        docxParams.setFontSize(params.getFontSize());
        docxParams.setTitleFontSize(params.getTitleFontSize());
        docxParams.setTextColor(params.getTextColor());
        docxParams.setTitleColor(params.getTitleColor());
        docxParams.setAlignment(params.getAlignment());
        docxParams.setLineSpacing(params.getLineSpacing());
        docxParams.setJustify(params.getJustify());
        
        // 如果内容包含HTML标签，使用HTML转Word
        if (params.getContent() != null && params.getContent().matches("(?is).*<\\s*(?:!doctype|html|body|p|div|h[1-6]|ul|ol|li|table|strong|b|em|i|br)(?:\\s|>|/).*")) {
            return writeHtmlToDocx(params);
        }
        
        return writeDocxTool.renderBytes(docxParams);
    }

    /**
     * 写入PowerPoint
     */
    private byte[] writePptx(WriteDocumentParams params) throws Exception {
        WritePptxParams pptxParams = new WritePptxParams();
        pptxParams.setPath(params.getPath());
        pptxParams.setTitle(params.getTitle() != null ? params.getTitle() : "演示文稿");
        pptxParams.setSlides(params.getContent());
        pptxParams.setAuthor(params.getAuthor());
        pptxParams.setSize(params.getSlideSizeOrDefault());
        
        return writePptxTool.renderBytes(pptxParams);
    }

    /**
     * 写入Excel
     */
    private byte[] writeXlsx(WriteDocumentParams params) throws Exception {
        WriteXlsxParams xlsxParams = new WriteXlsxParams();
        xlsxParams.setPath(params.getPath());
        xlsxParams.setSheetName("Sheet1");
        xlsxParams.setData(params.getContent());
        xlsxParams.setHeaders(params.getHeaders());
        xlsxParams.setAutoSizeColumns(true);
        
        return writeXlsxTool.renderBytes(xlsxParams);
    }

    /**
     * HTML转Word
     */
    private byte[] writeHtmlToDocx(WriteDocumentParams params) throws Exception {
        HtmlToDocxParams htmlParams = new HtmlToDocxParams();
        htmlParams.setPath(params.getPath());
        htmlParams.setHtmlContent(params.getContent());
        htmlParams.setTitle(params.getTitle());
        htmlParams.setAuthor(params.getAuthor());
        htmlParams.setPreserveStyles(params.isPreserveStylesOrDefault());
        
        return htmlToDocxTool.renderBytes(htmlParams);
    }

    private byte[] renderText(String content) throws Exception {
        if (content == null) throw new IllegalArgumentException("缺少文档 content 参数");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        return DocumentResourceBudget.serialize(out -> out.write(bytes));
    }
}
