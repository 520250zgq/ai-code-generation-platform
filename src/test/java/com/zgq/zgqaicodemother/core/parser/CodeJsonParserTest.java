package com.zgq.zgqaicodemother.core.parser;

import com.zgq.zgqaicodemother.ai.model.HtmlCodeResult;
import com.zgq.zgqaicodemother.ai.model.MultiFileCodeResult;
import com.zgq.zgqaicodemother.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型 JSON 解析测试：严格 JSON 正常解析，未转义引号/尾部 Markdown 分隔线可以宽松恢复，
 * 真正被截断的 HTML 仍然失败，避免保存半份网站。
 */
class CodeJsonParserTest {

    private static final String COMPLETE_HTML =
            "<!DOCTYPE html><html><head><title>t</title></head><body class=\"hero\">"
                    + "<h1>Hello</h1><script>const s = \"x\";</script></body></html>";

    @Test
    void parsesValidJsonStrictly() {
        String json = "{\"htmlCode\":\"<html><body>ok</body></html>\",\"description\":\"ok\"}";

        HtmlCodeResult result = CodeJsonParser.parse(json, HtmlCodeResult.class, "htmlCode、description");

        assertEquals("<html><body>ok</body></html>", result.getHtmlCode());
        assertEquals("ok", result.getDescription());
    }

    @Test
    void parsesDescriptionFirstJsonForStreamingUi() {
        String json = "{\"description\":\"先生成说明\",\"htmlCode\":\"<html><body>ok</body></html>\"}";

        HtmlCodeResult result = CodeJsonParser.parse(json, HtmlCodeResult.class, "htmlCode、description");

        assertEquals("先生成说明", result.getDescription());
        assertEquals("<html><body>ok</body></html>", result.getHtmlCode());
    }

    @Test
    void recoversHtmlWithUnescapedInnerQuotes() {
        String json = "{\"htmlCode\":\"" + COMPLETE_HTML + "\",\"description\":\"包含 class=\\\"hero\\\" 的页面\"}";

        HtmlCodeResult result = CodeJsonParser.parse(json, HtmlCodeResult.class, "htmlCode、description");

        assertEquals(COMPLETE_HTML, result.getHtmlCode());
        assertTrue(result.getDescription().contains("hero"));
    }

    @Test
    void recoversJsonWithTrailingMarkdownSeparator() {
        String json = "{\"htmlCode\":\"<html><body>ok</body></html>\",\"description\":\"ok\"}\n---\n";

        HtmlCodeResult result = CodeJsonParser.parse(json, HtmlCodeResult.class, "htmlCode、description");

        assertEquals("<html><body>ok</body></html>", result.getHtmlCode());
        assertEquals("ok", result.getDescription());
    }

    @Test
    void recoversMultiFileJsonWithUnescapedQuotes() {
        String json = "{\"htmlCode\":\"<html><body class=\\\"hero\\\">ok</body></html>\","
                + "\"cssCode\":\".hero { content: \\\"x\\\"; }\","
                + "\"jsCode\":\"console.log(\\\"x\\\");\","
                + "\"description\":\"ok\"}";

        MultiFileCodeResult result = CodeJsonParser.parse(json, MultiFileCodeResult.class,
                "htmlCode、cssCode、jsCode、description");

        assertEquals("<html><body class=\"hero\">ok</body></html>", result.getHtmlCode());
        assertEquals(".hero { content: \"x\"; }", result.getCssCode());
        assertEquals("console.log(\"x\");", result.getJsCode());
    }

    @Test
    void rejectsTruncatedHtmlInsteadOfSavingHalfPage() {
        String truncated = "<!DOCTYPE html><html><body class=\"hero\"><h1>partial";
        String json = "{\"htmlCode\":\"" + truncated + "\",\"description\":\"partial\"}";

        assertThrows(BusinessException.class,
                () -> CodeJsonParser.parse(json, HtmlCodeResult.class, "htmlCode、description"));
    }
}
