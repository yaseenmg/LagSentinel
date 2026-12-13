package com.yaseen.lagsentinel;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Defense-in-depth redaction for private identity and location fields before any log policy or writer sees a line. */
final class PrivacyRedactor {
    /**
     * Identity-bearing keys. Audit L15: the bare {@code user} key was removed - ITEM_USE_START uses it for a
     * non-player entity and the redaction swallowed the whole following description.
     */
    private static final Pattern PRIVATE_TEXT_VALUE = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])((?:player_name|player_display_name|username|user_name|account_name|os_user|player|actor|world|world_name|level_name|dimension|server_address|server_ip|display|item_name))=.*?(?=\\s+[A-Za-z_][A-Za-z0-9_]*=|$)");
    private static final Pattern PRIVATE_ID_VALUE = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])((?:observer_uuid|target_uuid|player_uuid|uuid))=[^\\s]+");
    private static final Pattern LOCATION_VALUE = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])((?:player_pos|entity_pos|relative_pos|rel_pos_to_player|block_pos|spawn_pos|coordinates|position|pos))=[^\\s]+");
    /** Audit L15: single-letter x/y/z are ordinary fields in shader/texture/geometry lines; only the
     *  explicitly coordinate-shaped keys are redacted. */
    private static final Pattern COORDINATE_VALUE = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])((?:chunk_x|chunk_z|block_x|block_y|block_z|player_x|player_y|player_z|entity_x|entity_y|entity_z|relative_x|relative_y|relative_z))=[^\\s]+");
    private static final Pattern RAW_UUID = Pattern.compile(
            "(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
    /** Free-text install/home paths carry the OS user name (audit M5); they are not key=value fields. */
    private static final Pattern WINDOWS_HOME = Pattern.compile("(?i)([A-Z]:\\\\Users\\\\)([^\\\\\\s\"']+)");
    private static final Pattern UNIX_HOME = Pattern.compile("(?i)(/home/|/Users/)([^/\\s\"']+)");
    /** Player names of the running server, when the caller can supply them. */
    private static volatile Set<String> knownNames = Set.of();
    private static volatile Pattern knownNamesPattern;

    private PrivacyRedactor() {}

    /** Names to remove from free text; short names are skipped so a one-letter name cannot eat the log. */
    static void setKnownNames(Collection<String> names) {
        if (names == null || names.isEmpty()) {
            knownNames = Set.of();
            knownNamesPattern = null;
            return;
        }
        Set<String> kept = new java.util.HashSet<>();
        for (String name : names) if (name != null && name.length() >= 4) kept.add(name);
        knownNames = Set.copyOf(kept);
        if (kept.isEmpty()) { knownNamesPattern = null; return; }
        StringBuilder alternatives = new StringBuilder();
        for (String name : kept) {
            if (alternatives.length() > 0) alternatives.append('|');
            alternatives.append(Pattern.quote(name));
        }
        knownNamesPattern = Pattern.compile("(?i)(?<![A-Za-z0-9_])(" + alternatives + ")(?![A-Za-z0-9_])");
    }

    private static String replace(Pattern pattern, String text) {
        var matcher = pattern.matcher(text);
        return matcher.find() ? matcher.replaceAll("$1=<redacted>") : text;
    }

    static String redact(String line) {
        if (line == null || line.isEmpty()) return line;
        String result = replace(PRIVATE_TEXT_VALUE, line);
        result = replace(PRIVATE_ID_VALUE, result);
        result = replace(LOCATION_VALUE, result);
        result = replace(COORDINATE_VALUE, result);
        var uuid = RAW_UUID.matcher(result);
        if (uuid.find()) result = uuid.replaceAll("<redacted>");
        // free text: home directories and, when the server told us, player names
        var windowsHome = WINDOWS_HOME.matcher(result);
        if (windowsHome.find()) result = windowsHome.replaceAll("$1<redacted>");
        var unixHome = UNIX_HOME.matcher(result);
        if (unixHome.find()) result = unixHome.replaceAll("$1<redacted>");
        Pattern names = knownNamesPattern;
        if (names != null) {
            var nameMatcher = names.matcher(result);
            if (nameMatcher.find()) result = nameMatcher.replaceAll("<redacted>");
        }
        return result;
    }
}
