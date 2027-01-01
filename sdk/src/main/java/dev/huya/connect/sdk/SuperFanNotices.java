package dev.huya.connect.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

import static dev.huya.connect.sdk.HuyaEvent.SuperFan;
import static dev.huya.connect.sdk.Jce.*;
import static dev.huya.connect.sdk.Protocol.optionalNumber;

/** Public display text is evidence of a notice only, never an authenticated purchase. */
final class SuperFanNotices {
    private static final Pattern NOTICE = Pattern.compile(
            "(开通|续费|续订)(?:了|成功)?\\s*(?:超级粉丝|超粉)\\s*+(Plus)?(?!\\s*(?:虎粮|卡|礼包|徽章|[a-z]))",
            Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .streamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder().maxNestingDepth(16).build()).build())
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private SuperFanNotices() {}

    static SuperFan project(HuyaEvent.Message message) {
        List<Field> f = message.jce();
        if (message.uri() == 6245) {
            Field info = find(f, 2);
            if (info != null && info.type() != 10) throw new IllegalArgumentException("Invalid SuperFansInfo");
            var state = info == null ? List.<Field>of() : info.fields();
            Long variety = optionalNumber(state, 3);
            var product = Long.valueOf(1).equals(variety) ? SuperFan.Product.PLUS
                    : Long.valueOf(0).equals(variety) ? SuperFan.Product.ORDINARY : SuperFan.Product.UNKNOWN;
            return new SuperFan(message, id(f, 1), knownUser(f, 0), product, SuperFan.Hint.UNKNOWN,
                    optionalNumber(f, 3), variety, optionalNumber(state, 1), optionalNumber(state, 0), null, null);
        }
        if (message.uri() == 10079) {
            Field formatted = find(f, 0);
            if (formatted == null || formatted.type() != 10) return null;
            var content = new StringBuilder();
            appendFormatted(formatted.fields(), content);
            return parse(message, id(f, 2), null, content, null, null);
        }
        // Require visible text. Metadata can flag conflicting evidence, never create an event.
        SuperFan found = null;
        for (int tag : new int[]{2, 1}) {
            Field blocks = find(f, tag);
            if (blocks == null || blocks.type() != 9) continue;
            for (Field block : blocks.fields()) {
                if (block.type() != 10) continue;
                Field items = find(block.fields(), 2);
                if (items == null || items.type() != 9) continue;
                var parts = items.fields();
                int n = parts.size();
                if (n == 0) continue;
                // Known template: avatar, nickname, action phrase, product. Never search
                // the user-controlled nickname or an action URL for purchase keywords.
                String content = n == 1 ? part(parts.get(0),0) :
                        part(parts.get(n - 2),0) + part(parts.get(n - 1),0);
                var notice = parse(message, id(f, 0), knownUser(f, 6), content,
                        n == 4 ? part(parts.get(1),0) : null, n == 4 ? part(parts.get(0),2) : null);
                if (notice == null) continue;
                if (found != null && found.product() != notice.product()) return unknown(found);
                found = notice;
            }
        }
        if (found != null && find(f,3) != null) {
            String report = text(f,3,"");
            if (report.length() > 64 * 1024) return unknown(found);
            if (!report.isBlank()) {
                try {
                    String label = JSON.readTree(report.replace("&quot;","\"")).path("barrage_name").asText("");
                    if (!label.isBlank() && (!label.contains("超粉") ||
                            label.toUpperCase(java.util.Locale.ROOT).contains("PLUS") != (found.product() == SuperFan.Product.PLUS)))
                        return unknown(found);
                } catch (IOException ignored) { return unknown(found); }
            }
        }
        return found;
    }
    private static String part(Field field, int tag) {
        return field.type() == 10 ? text(field.fields(),tag,"") : "";
    }
    private static SuperFan unknown(SuperFan fan) {
        return new SuperFan(fan.message(),fan.presenterUid(),fan.userUid(),SuperFan.Product.UNKNOWN,
                SuperFan.Hint.UNKNOWN,null,null,null,null,fan.displayName(),fan.displayIcon());
    }
    private static String knownUser(List<Field> fields, int tag) {
        String uid = id(fields, tag);
        return "0".equals(uid) ? null : uid;
    }
    private static void appendFormatted(List<Field> fields, StringBuilder text) {
        for (var field : fields) {
            if (field.type() == 9 || field.type() == 10) appendFormatted(field.fields(), text);
            else if (field.type() == 6 || field.type() == 7) text.append(field.text());
        }
    }
    private static SuperFan parse(HuyaEvent.Message message, String target, String user, CharSequence content,
                                  String name, String icon) {
        var match = NOTICE.matcher(content);
        if (!match.find()) return null;
        var product = match.group(2) == null ? SuperFan.Product.ORDINARY : SuperFan.Product.PLUS;
        var hint = "开通".equals(match.group(1)) ? SuperFan.Hint.OPEN_TEXT : SuperFan.Hint.RENEWAL;
        if (match.find()) {
            product = SuperFan.Product.UNKNOWN;
            hint = SuperFan.Hint.UNKNOWN;
        }
        return new SuperFan(message, target, user, product, hint, null, null, null, null, name, icon);
    }
}
