package com.zgq.zgqaicodemother.core.parser;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.zgq.zgqaicodemother.ai.model.HtmlCodeResult;
import com.zgq.zgqaicodemother.ai.model.MultiFileCodeResult;
import com.zgq.zgqaicodemother.exception.BusinessException;
import com.zgq.zgqaicodemother.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the complete JSON response after all streaming fragments are collected.
 *
 * <p>模型在 JSON 模式下仍然可能返回“看起来像 JSON、但字符串里有未转义双引号/换行、
 * 末尾多一个 Markdown 分隔线”的内容。严格 Jackson 解析会直接失败，用户看到的就是
 * “AI 返回的 JSON 代码不完整”。这里先走严格解析，失败后再用字段扫描做一次宽松恢复，
 * 只有确实无法恢复（例如 HTML 被截断）时才报错。</p>
 */
@Slf4j
final class CodeJsonParser {

    private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .build();

    private static final Pattern JSON_CODE_PATTERN = Pattern.compile(
            "\\A```json[\\t ]*\\R([\\s\\S]*?)\\R?```\\s*\\z", Pattern.CASE_INSENSITIVE);

    private static final Set<String> HTML_FIELDS = Set.of("htmlCode", "description");

    private static final Set<String> MULTI_FILE_FIELDS = Set.of(
            "htmlCode", "cssCode", "jsCode", "description");

    private CodeJsonParser() {
    }

    /**
     * 校验并去除模型响应首尾空白，空白响应直接转为业务异常。
     */
    static String requireContent(String codeContent) {
        if (codeContent == null || codeContent.isBlank()) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "模型返回代码内容不能为空");
        }
        return codeContent.strip();
    }

    /**
     * 判断模型返回的是 JSON 对象还是 JSON 代码围栏，供解析器选择解析分支。
     */
    static boolean isJsonResponse(String content) {
        return content.startsWith("{") || content.startsWith("[")
                || content.regionMatches(true, 0, "```json", 0, 7);
    }

    /**
     * 把完整 JSON 或 ```json 围栏解析为指定结果类型，并校验必需字段。
     */
    static <T> T parse(String content, Class<T> resultType, String requiredFields) {
        String json = content;
        if (content.startsWith("```")) {
            Matcher matcher = JSON_CODE_PATTERN.matcher(content);
            if (!matcher.matches()) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, "AI 响应的 JSON 代码围栏不完整或格式错误");
            }
            json = matcher.group(1);
        }
        try {
            // DTO @JsonCreator constructors validate required, nonblank fields.
            T result = OBJECT_MAPPER.readValue(json, resultType);
            if (result == null) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, "AI 响应 JSON 必须为非空代码结果对象");
            }
            return result;
        } catch (JsonProcessingException e) {
            T recovered = recoverLeniently(content, resultType);
            if (recovered != null) {
                return recovered;
            }
            BusinessException exception = new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "AI 返回的 JSON 代码不完整或格式错误（可能达到输出长度上限），请重试；必须包含字段：" + requiredFields);
            exception.initCause(e);
            throw exception;
        }
    }

    /**
     * 宽松恢复：从第一个 { 到最后一个 } 截取对象，再按已知字段名扫描字符串。
     *
     * <p>适用于模型把 HTML/CSS 里的双引号原样输出、或 JSON 末尾多出 {@code ---} 的情况；
     * 对真正被截断的 HTML（缺少 {@code </html>}）仍然返回 null，避免保存半份网站。</p>
     */
    @SuppressWarnings("unchecked")
    private static <T> T recoverLeniently(String content, Class<T> resultType) {
        String object = extractObject(content);
        if (object == null) {
            return null;
        }
        if (resultType == HtmlCodeResult.class) {
            Map<String, String> fields = extractFields(object, HTML_FIELDS);
            String html = fields.get("htmlCode");
            String description = fields.get("description");
            if (isBlank(html) || isBlank(description) || !looksCompleteHtml(html)) {
                return null;
            }
            HtmlCodeResult result = new HtmlCodeResult();
            result.setHtmlCode(html.strip());
            result.setDescription(description.strip());
            log.warn("模型 JSON 格式不规范，已宽松恢复 HTML 字段，htmlLength={}，descriptionLength={}",
                    html.length(), description.length());
            return (T) result;
        }
        if (resultType == MultiFileCodeResult.class) {
            Map<String, String> fields = extractFields(object, MULTI_FILE_FIELDS);
            String html = fields.get("htmlCode");
            String css = fields.get("cssCode");
            String js = fields.get("jsCode");
            String description = fields.get("description");
            if (isBlank(html) || isBlank(css) || isBlank(js) || isBlank(description)
                    || !looksCompleteHtml(html)) {
                return null;
            }
            MultiFileCodeResult result = new MultiFileCodeResult();
            result.setHtmlCode(html.strip());
            result.setCssCode(css.strip());
            result.setJsCode(js.strip());
            result.setDescription(description.strip());
            log.warn("模型 JSON 格式不规范，已宽松恢复多文件字段，htmlLength={}，cssLength={}，jsLength={}",
                    html.length(), css.length(), js.length());
            return (T) result;
        }
        return null;
    }

    /**
     * 从模型响应中截取最外层 JSON 对象，自动跳过 Markdown 围栏和前后的解释文字。
     */
    private static String extractObject(String content) {
        // 两个相邻对象（例如模型把答案重复一遍）不尝试恢复，避免把错误响应当成成功。
        if (Pattern.compile("}\\s*\\{").matcher(content).find()) {
            return null;
        }
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return content.substring(start, end + 1);
    }

    /**
     * 按已知字段扫描字符串值；遇到未转义的内部双引号时，只有它后面紧跟 , 或 } 才视为结束，
     * 否则当作 HTML/CSS 内容中的双引号继续读取。
     */
    private static Map<String, String> extractFields(String object, Set<String> fieldNames) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String fieldName : fieldNames) {
            int keyStart = indexOfKey(object, fieldName, 0);
            if (keyStart < 0) {
                continue;
            }
            int colon = object.indexOf(':', keyStart + fieldName.length() + 2);
            if (colon < 0) {
                continue;
            }
            int valueStart = skipWhitespace(object, colon + 1);
            if (valueStart >= object.length() || object.charAt(valueStart) != '"') {
                continue;
            }
            int contentStart = valueStart + 1;
            int valueEnd = findNextFieldBoundary(object, contentStart, fieldNames, fieldName);
            if (valueEnd <= contentStart) {
                continue;
            }
            String raw = object.substring(contentStart, valueEnd).stripTrailing();
            if (raw.endsWith(",")) {
                raw = raw.substring(0, raw.length() - 1).stripTrailing();
            }
            if (raw.endsWith("\"") && !isEscaped(raw, raw.length() - 1)) {
                raw = raw.substring(0, raw.length() - 1);
            }
            values.put(fieldName, unescape(raw));
        }
        return values;
    }

    /**
     * 找到当前字段值的结束位置：下一个字段的 , "name": 之前，或者最后一个 } 之前。
     */
    private static int findNextFieldBoundary(String object, int from,
                                             Set<String> fieldNames, String currentField) {
        int boundary = object.lastIndexOf('}');
        if (boundary < from) {
            boundary = object.length();
        }
        for (String other : fieldNames) {
            if (other.equals(currentField)) {
                continue;
            }
            int keyStart = indexOfKey(object, other, from);
            if (keyStart < 0) {
                continue;
            }
            int comma = object.lastIndexOf(',', keyStart);
            if (comma >= from) {
                boundary = Math.min(boundary, comma);
            } else {
                boundary = Math.min(boundary, keyStart);
            }
        }
        return boundary;
    }

    /**
     * 查找形如 "field": 的键，避免匹配到 HTML 内容中的普通同名文本。
     */
    private static int indexOfKey(String source, String fieldName, int from) {
        String needle = '"' + fieldName + '"';
        int index = source.indexOf(needle, from);
        while (index >= 0) {
            int next = skipWhitespace(source, index + needle.length());
            if (next < source.length() && source.charAt(next) == ':') {
                return index;
            }
            index = source.indexOf(needle, index + needle.length());
        }
        return -1;
    }

    private static int skipWhitespace(String source, int index) {
        int current = index;
        while (current < source.length() && Character.isWhitespace(source.charAt(current))) {
            current++;
        }
        return current;
    }

    private static boolean isEscaped(String source, int quoteIndex) {
        int backslashes = 0;
        for (int i = quoteIndex - 1; i >= 0 && source.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return backslashes % 2 == 1;
    }

    /**
     * 宽松反转义 JSON 字符串；非法转义保留原字符，避免 HTML 内容被吞掉。
     */
    private static String unescape(String raw) {
        StringBuilder value = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch != '\\' || i + 1 >= raw.length()) {
                value.append(ch);
                continue;
            }
            char escaped = raw.charAt(++i);
            switch (escaped) {
                case '"', '\\', '/' -> value.append(escaped);
                case 'b' -> value.append('\b');
                case 'f' -> value.append('\f');
                case 'n' -> value.append('\n');
                case 'r' -> value.append('\r');
                case 't' -> value.append('\t');
                case 'u' -> {
                    if (i + 4 < raw.length()) {
                        String hex = raw.substring(i + 1, i + 5);
                        try {
                            value.append((char) Integer.parseInt(hex, 16));
                            i += 4;
                        } catch (NumberFormatException e) {
                            value.append("\\u");
                        }
                    } else {
                        value.append("\\u");
                    }
                }
                default -> value.append('\\').append(escaped);
            }
        }
        return value.toString();
    }

    private static boolean looksCompleteHtml(String html) {
        return html.toLowerCase(Locale.ROOT).contains("</html>");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
