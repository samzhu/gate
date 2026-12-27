package io.github.samzhu.gate.util;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 從 provider usage object 只保留數字、巢狀用量與核准的分類欄位。 */
public final class UsageDataSanitizer {
    private static final Set<String> CLASSIFICATION_FIELDS = Set.of("service_tier", "inference_geo", "type");
    private static final Pattern CLASSIFICATION_VALUE = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern SENSITIVE_NAME = Pattern.compile(".*(prompt|content|text|message|credential|secret|access.?token|refresh.?token|bearer|api.?key|authorization|cookie|header|email|user.?id).*", Pattern.CASE_INSENSITIVE);

    private UsageDataSanitizer() {}

    /**
     * Sanitize a usage root. Non-object roots produce null.
     * @param usage provider usage node
     * @param mapper application JSON mapper
     * @return filtered usage object or null if it has no allowed members
     */
    public static JsonNode sanitize(JsonNode usage, ObjectMapper mapper) {
        if (usage == null || !usage.isObject()) return null;
        JsonNode result = filterObject(usage, mapper);
        return result.size() == 0 ? null : result;
    }

    private static JsonNode filterObject(JsonNode source, ObjectMapper mapper) {
        var result = mapper.createObjectNode();
        for (var entry : source.properties()) {
            String name = entry.getKey();
            if (SENSITIVE_NAME.matcher(name.toLowerCase(Locale.ROOT)).matches()) continue;
            JsonNode value = entry.getValue();
            if (value.isNumber()) {
                result.set(name, value.deepCopy());
            } else if (value.isObject()) {
                JsonNode nested = filterObject(value, mapper);
                if (nested.size() > 0) result.set(name, nested);
            } else if (value.isArray()) {
                JsonNode nested = filterArray(value, mapper);
                if (nested.size() > 0) result.set(name, nested);
            } else if (CLASSIFICATION_FIELDS.contains(name) && value.isString()
                    && CLASSIFICATION_VALUE.matcher(value.asString()).matches()) {
                result.set(name, value.deepCopy());
            }
        }
        return result;
    }

    private static JsonNode filterArray(JsonNode source, ObjectMapper mapper) {
        var result = mapper.createArrayNode();
        for (JsonNode value : source) {
            if (value.isNumber()) result.add(value.deepCopy());
            else if (value.isObject()) {
                JsonNode nested = filterObject(value, mapper);
                if (nested.size() > 0) result.add(nested);
            }
        }
        return result;
    }
}
