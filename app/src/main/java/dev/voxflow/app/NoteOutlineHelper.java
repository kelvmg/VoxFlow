package dev.voxflow.app;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java Markdown section parser for Note reading mode:
 * extracts headings for the Outline (TOC), splits H2 sections for
 * collapsible display (ignoring headings inside fenced code blocks),
 * and computes search match counts & auto-expanded H2 sections.
 */
final class NoteOutlineHelper {

    interface VisibleTextExtractor {
        String extract(String markdown);
    }

    static final class HeadingItem {
        final int level; // 1..3
        final String title;
        final String visibleTitle;
        final int sectionIndex;
        final int occurrenceIndex; // 0-based occurrence of visibleTitle across document
        final int sectionOccurrenceIndex; // 0-based occurrence within its section body

        HeadingItem(int level, String title, String visibleTitle, int sectionIndex,
                    int occurrenceIndex, int sectionOccurrenceIndex) {
            this.level = level;
            this.title = title;
            this.visibleTitle = visibleTitle == null ? "" : visibleTitle.trim();
            this.sectionIndex = sectionIndex;
            this.occurrenceIndex = occurrenceIndex;
            this.sectionOccurrenceIndex = sectionOccurrenceIndex;
        }
    }

    static final class Section {
        final int index;
        @Nullable final String h2Title; // raw title after "## ", null for preamble before first H2
        @Nullable final String h2RawLine; // full original ATX heading line (e.g. "## 1. План ##")
        final String bodyMarkdown;
        final int startLine;
        final int endLine; // exclusive

        Section(int index, @Nullable String h2Title, @Nullable String h2RawLine,
                String bodyMarkdown, int startLine, int endLine) {
            this.index = index;
            this.h2Title = h2Title;
            this.h2RawLine = h2RawLine;
            this.bodyMarkdown = bodyMarkdown == null ? "" : bodyMarkdown;
            this.startLine = startLine;
            this.endLine = endLine;
        }

        boolean isH2() {
            return h2Title != null;
        }

        boolean matchesQuery(String query) {
            return matchesQuery(query, NoteOutlineHelper::visibleText);
        }

        boolean matchesQuery(String query, VisibleTextExtractor extractor) {
            if (query == null || query.trim().isEmpty()) return false;
            VisibleTextExtractor ex = extractor == null ? NoteOutlineHelper::visibleText : extractor;
            String needle = query.trim().toLowerCase(Locale.ROOT);
            if (h2RawLine != null && ex.extract(h2RawLine).toLowerCase(Locale.ROOT).contains(needle)) return true;
            return ex.extract(bodyMarkdown).toLowerCase(Locale.ROOT).contains(needle);
        }
    }

    static final class Document {
        final List<Section> sections;
        final List<HeadingItem> headings;
        final boolean hasH2Sections;

        Document(List<Section> sections, List<HeadingItem> headings, boolean hasH2Sections) {
            this.sections = sections;
            this.headings = headings;
            this.hasH2Sections = hasH2Sections;
        }
    }

    private NoteOutlineHelper() {}

    static Document parse(@Nullable String markdown) {
        return parse(markdown, NoteOutlineHelper::visibleText);
    }

    static Document parse(@Nullable String markdown, @Nullable VisibleTextExtractor extractor) {
        VisibleTextExtractor ex = extractor == null ? NoteOutlineHelper::visibleText : extractor;
        String src = markdown == null ? "" : markdown;
        String[] lines = src.split("\\r?\\n", -1);

        List<Section> sections = new ArrayList<>();
        List<HeadingItem> headings = new ArrayList<>();
        java.util.Map<String, Integer> headingOccurrences = new java.util.HashMap<>();
        java.util.Map<String, Integer> sectionOccurrences = new java.util.HashMap<>();

        String currentH2 = null;
        String currentH2RawLine = null;
        int currentStartLine = 0;
        StringBuilder currentBody = new StringBuilder();
        boolean inFence = false;
        boolean hasH2 = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                appendLine(currentBody, line);
                continue;
            }
            if (!inFence) {
                int level = headingLevel(trimmed);
                if (level == 2) {
                    if (currentH2 != null || currentBody.length() > 0) {
                        sections.add(new Section(sections.size(), currentH2, currentH2RawLine,
                                currentBody.toString(), currentStartLine, i));
                        currentBody.setLength(0);
                    }
                    hasH2 = true;
                    currentH2 = trimmed.substring(2).trim();
                    currentH2RawLine = trimmed;
                    currentStartLine = i;
                    // Preserve full ATX heading context (e.g. "## 1. План ##") so Markwon does not
                    // misparse numbered headings as ordered lists or keep closing '#' tokens.
                    String vis = ex.extract(trimmed).trim();
                    String key = level + ":" + vis.toLowerCase(Locale.ROOT);
                    int occ = headingOccurrences.containsKey(key) ? headingOccurrences.get(key) + 1 : 0;
                    headingOccurrences.put(key, occ);
                    sectionOccurrences.clear();
                    headings.add(new HeadingItem(2, currentH2, vis, sections.size(), occ, 0));
                    continue;
                } else if (level == 1 || level == 3) {
                    String title = trimmed.substring(level).trim();
                    if (!title.isEmpty()) {
                        String vis = ex.extract(trimmed).trim();
                        String key = level + ":" + vis.toLowerCase(Locale.ROOT);
                        int occ = headingOccurrences.containsKey(key) ? headingOccurrences.get(key) + 1 : 0;
                        headingOccurrences.put(key, occ);
                        int secOcc = sectionOccurrences.containsKey(key) ? sectionOccurrences.get(key) + 1 : 0;
                        sectionOccurrences.put(key, secOcc);
                        headings.add(new HeadingItem(level, title, vis, sections.size(), occ, secOcc));
                    }
                }
            }
            appendLine(currentBody, line);
        }

        if (currentH2 != null || currentBody.length() > 0 || sections.isEmpty()) {
            sections.add(new Section(sections.size(), currentH2, currentH2RawLine,
                    currentBody.toString(), currentStartLine, lines.length));
        }

        return new Document(sections, headings, hasH2);
    }

    /**
     * Reassembles full markdown when a single section's body is updated (e.g. checkbox toggle).
     */
    static String replaceSectionBody(Document doc, int sectionIndex, String updatedBody) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < doc.sections.size(); i++) {
            Section s = doc.sections.get(i);
            if (out.length() > 0) out.append('\n');
            if (s.h2Title != null) {
                out.append(s.h2RawLine != null ? s.h2RawLine : "## " + s.h2Title);
                String body = (i == sectionIndex) ? (updatedBody == null ? "" : updatedBody) : s.bodyMarkdown;
                if (!body.isEmpty()) {
                    out.append('\n').append(body);
                }
            } else {
                out.append(i == sectionIndex ? (updatedBody == null ? "" : updatedBody) : s.bodyMarkdown);
            }
        }
        return out.toString();
    }

    /**
     * Returns whether section {@code s} should be rendered collapsed given user-collapsed
     * indices and an optional search query (any matching section auto-expands!).
     */
    static boolean isCollapsed(Section s, Set<Integer> collapsedIndices, @Nullable String query) {
        return isCollapsed(s, collapsedIndices, query, NoteOutlineHelper::visibleText);
    }

    static boolean isCollapsed(Section s, Set<Integer> collapsedIndices,
                               @Nullable String query, @Nullable VisibleTextExtractor extractor) {
        if (!s.isH2()) return false;
        if (query != null && !query.trim().isEmpty() && s.matchesQuery(query, extractor)) {
            return false;
        }
        return collapsedIndices != null && collapsedIndices.contains(s.index);
    }

    /**
     * Pure-Java fallback extractor that strips Markdown formatting while preserving
     * literal content inside inline code spans ({@code `a*b`} -> {@code a*b}) and
     * handling underscore emphasis ({@code _важная_} -> {@code важная}).
     */
    static String visibleText(@Nullable String markdown) {
        if (markdown == null || markdown.isEmpty()) return "";
        String[] lines = markdown.split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder(markdown.length());
        boolean inFence = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (out.length() > 0) out.append('\n');
            if (inFence) {
                out.append(line);
                continue;
            }
            String clean;
            if (line.matches("^\\s*#{1,6}\\s+.*")) {
                clean = line
                        .replaceFirst("^\\s*#{1,6}\\s+", "")
                        .replaceFirst("\\s+#+\\s*$", "");
            } else {
                clean = line
                        .replaceFirst("^\\s*>\\s?", "")
                        .replaceFirst("^\\s*[-*+]\\s+\\[[ xX]\\]\\s+", "")
                        .replaceFirst("^\\s*[-*+]\\s+", "");
            }
            out.append(stripInlinePreservingCode(clean));
        }
        return out.toString();
    }

    private static String stripInlinePreservingCode(String line) {
        StringBuilder sb = new StringBuilder(line.length());
        int n = line.length();
        int i = 0;
        while (i < n) {
            int tick = line.indexOf('`', i);
            if (tick < 0) {
                sb.append(stripNonCodeInline(line.substring(i)));
                break;
            }
            if (tick > i) {
                sb.append(stripNonCodeInline(line.substring(i, tick)));
            }
            int close = line.indexOf('`', tick + 1);
            if (close < 0) {
                sb.append(stripNonCodeInline(line.substring(tick)));
                break;
            }
            // Literal inline code content preserved verbatim (e.g. `a*b` -> a*b)
            sb.append(line, tick + 1, close);
            i = close + 1;
        }
        return sb.toString();
    }

    private static String stripNonCodeInline(String segment) {
        String s = segment.replaceAll("\\[([^\\]]+)\\]\\([^)]+\\)", "$1");
        s = s.replace("**", "").replace("__", "").replace("~~", "");
        s = s.replaceAll("(?<!\\w)_([^_]+)_(?!\\w)", "$1");
        s = s.replaceAll("\\*([^*]+)\\*", "$1");
        return s;
    }

    /** Counts case-insensitive non-overlapping occurrences of {@code query} in visible text. */
    static int countMatches(@Nullable String markdown, @Nullable String query) {
        return countMatches(markdown, query, NoteOutlineHelper::visibleText);
    }

    static int countMatches(@Nullable String markdown, @Nullable String query,
                            @Nullable VisibleTextExtractor extractor) {
        if (markdown == null || markdown.isEmpty() || query == null || query.trim().isEmpty()) return 0;
        VisibleTextExtractor ex = extractor == null ? NoteOutlineHelper::visibleText : extractor;
        return countInPlainText(ex.extract(markdown), query);
    }

    static int countInPlainText(@Nullable String plainText, @Nullable String query) {
        if (plainText == null || plainText.isEmpty() || query == null || query.trim().isEmpty()) return 0;
        String hay = plainText.toLowerCase(Locale.ROOT);
        String needle = query.trim().toLowerCase(Locale.ROOT);
        int count = 0;
        int idx = 0;
        while ((idx = hay.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static int headingLevel(String trimmed) {
        if (trimmed.startsWith("### ") && trimmed.length() > 4) return 3;
        if (trimmed.startsWith("## ") && trimmed.length() > 3) return 2;
        if (trimmed.startsWith("# ") && trimmed.length() > 2) return 1;
        return 0;
    }

    private static void appendLine(StringBuilder sb, String line) {
        if (sb.length() > 0) sb.append('\n');
        sb.append(line);
    }
}
