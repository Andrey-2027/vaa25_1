package org.ip.views.utr;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Internal tab identity is separate from the saved document ID and its shareable link. */
public final class UtrAddress {
    private UtrAddress() { }
    public record Request(Long id, String tab, String draft, boolean edit) { }

    public static boolean claims(String address) {
        if (address == null) return false;
        String path = address.split("\\?", 2)[0];
        return path.equals("/utr") || path.startsWith("/utr/");
    }

    public static Request parse(String address) {
        if (address == null) throw new IllegalArgumentException("Некорректная ссылка на отчёт");
        String[] parts = address.split("\\?", -1);
        if (parts.length > 2 || !parts[0].equals("/utr")) throw invalid();
        Map<String, String> query = new HashMap<>();
        if (parts.length == 2) {
            for (String pair : parts[1].split("&", -1)) {
                String[] value = pair.split("=", -1);
                if (value.length != 2 || !Set.of("id", "tab", "draft", "edit").contains(value[0])
                        || value[1].isBlank() || query.putIfAbsent(value[0], value[1]) != null) throw invalid();
            }
        }
        String id = query.get("id");
        if (id != null && !id.matches("[1-9][0-9]*")) throw invalid();
        Long documentId;
        try { documentId = id == null ? null : Long.valueOf(id); }
        catch (NumberFormatException invalid) { throw invalid(); }
        String tab = query.get("tab"), draft = query.get("draft");
        if (tab != null && !uuid(tab) || draft != null && !uuid(draft)
                || draft != null && (id != null || tab != null)) throw invalid();
        String edit = query.get("edit");
        if (edit != null && (!edit.equals("1") || documentId == null)) throw invalid();
        return new Request(documentId, tab, draft, edit != null);
    }

    public static String format(Long id, String tab) {
        return format(id, tab, false);
    }

    public static String format(Long id, String tab, boolean edit) {
        if (!uuid(tab) || id != null && id < 1 || edit && id == null) throw invalid();
        return "/utr?" + (id == null ? "" : "id=" + id + "&") + (edit ? "edit=1&" : "") + "tab=" + tab;
    }

    private static boolean uuid(String value) {
        if (value == null) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Некорректная ссылка на отчёт");
    }
}
