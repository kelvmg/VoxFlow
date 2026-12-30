package dev.voxflow.app;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java Markdown helpers for VoxFlow journal items:
 * <ul>
 *   <li>Obsidian/Syncthing-compatible {@code .md} serialization with YAML frontmatter
 *       for notes, voice recordings, and saved dialogues.</li>
 *   <li>Deterministic, Unicode-safe filenames ({@code YYYY-MM-DD_slug_id.md}) that allow
 *       updating and renaming mirrored files without duplicates.</li>
 *   <li>Clean single-line preview stripping for list cards.</li>
 *   <li>Pure task-list checkbox toggling ({@code - [ ]} <-> {@code - [x]}) skipping code fences.</li>
 *   <li>Editor formatting operations for the Markdown toolbar.</li>
 * </ul>
 */
final class JournalMarkdownFormatter {
    enum FormatAction {
        H2,
        BOLD,
        ITALIC,
        BULLET,
        CHECKLIST,
        QUOTE,
        CODE,
        STRIKE
    }

    static final class EditResult {
        final String text;
        final int selectionStart;
        final int selectionEnd;

        EditResult(String text, int selectionStart, int selectionEnd) {
            this.text = text;
            this.selectionStart = selectionStart;
            this.selectionEnd = selectionEnd;
        }
    }

    private static final Pattern TASK_LINE = Pattern.compile("^(\\s*[-*+]\\s+\\[)([ xX])(\\](?:\\s+.*)?)$");
    private static final Pattern LINK_MD = Pattern.compile("\\[([^\\]]+)\\]\\([^)]+\\)");
    private static final Pattern IMAGE_MD = Pattern.compile("!\\[([^\\]]*)\\]\\([^)]+\\)");
    private static final Pattern HEADING_PREFIX = Pattern.compile("(?m)^\\s{0,3}#{1,6}\\s+");
    private static final Pattern QUOTE_PREFIX = Pattern.compile("(?m)^\\s{0,3}>\\s?");
    private static final Pattern CODE_FENCE = Pattern.compile("(?m)^\\s*(```|~~~).*$");
    private static final Pattern UNSAFE_FILENAME = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]+");
    private static final Pattern MULTI_UNDERSCORE = Pattern.compile("[\\s_]+");

    private JournalMarkdownFormatter() {}

    static String subfolderForKind(String kind) {
        if (JournalEntry.KIND_RECORDING.equals(kind)) return "Recordings";
        if (JournalEntry.KIND_DIALOGUE.equals(kind)) return "Dialogues";
        return "Notes";
    }

    static String buildFileName(JournalEntry entry) {
        return buildFileNameWithExt(entry, ".md");
    }

    static String buildAudioFileName(JournalEntry entry) {
        String ext = ".m4a";
        if (entry != null && entry.audioPath != null) {
            int dot = entry.audioPath.lastIndexOf('.');
            if (dot > 0 && dot < entry.audioPath.length() - 1) {
                String candidate = entry.audioPath.substring(dot).toLowerCase(Locale.US);
                if (candidate.matches("\\.[a-z0-9]{2,5}")) {
                    ext = candidate;
                }
            }
        }
        return buildFileNameWithExt(entry, ext);
    }

    private static String buildFileNameWithExt(JournalEntry entry, String ext) {
        long ts = entry.createdAt > 0 ? entry.createdAt : System.currentTimeMillis();
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        String datePart = df.format(new Date(ts));

        String rawTitle = entry.title == null ? "" : entry.title.trim();
        if (rawTitle.isEmpty()) {
            rawTitle = entry.isRecording() ? "recording" : (entry.isDialogue() ? "dialogue" : "note");
        }
        String safe = UNSAFE_FILENAME.matcher(rawTitle).replaceAll(" ").trim();
        safe = MULTI_UNDERSCORE.matcher(safe).replaceAll("_");
        // Trim leading/trailing dots or underscores that behave poorly on FAT/Android.
        safe = safe.replaceAll("^[._]+|[._]+$", "");
        if (safe.isEmpty()) safe = "entry";
        if (safe.length() > 48) {
            safe = safe.substring(0, 48).replaceAll("[._]+$", "");
            if (safe.isEmpty()) safe = "entry";
        }
        if (entry.id > 0) {
            return datePart + "_" + safe + "_" + entry.id + ext;
        }
        return datePart + "_" + safe + ext;
    }

    static String fileSuffixForId(long id) {
        return "_" + id + ".md";
    }

    /**
     * Verifies that a Markdown document header belongs to VoxFlow for the exact
     * {@code expectedKind} and {@code expectedId} based strictly on top-level
     * (unindented) YAML frontmatter fields. Rejects empty/malformed headers,
     * nested/indented lines, block scalars, quoted/spaced conflicting keys,
     * missing closing delimiters, and duplicate {@code id}, {@code type}, or
     * {@code source} keys.
     */
    static boolean isVoxFlowOwnedMarkdown(String headerText, String expectedKind, long expectedId) {
        return isVoxFlowOwnedMarkdown(headerText, expectedKind, expectedId, false);
    }

    static boolean isVoxFlowOwnedMarkdown(String headerText, String expectedKind,
                                          long expectedId, boolean truncated) {
        if (headerText == null || expectedId <= 0 || expectedKind == null || expectedKind.isEmpty()) {
            return false;
        }
        String normalized = headerText.replace("\r\n", "\n");
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }
        if (!normalized.startsWith("---\n")) {
            return false;
        }
        int closingLineStart = findFrontmatterClosing(normalized, truncated);
        if (closingLineStart <= 4) {
            // Missing closing delimiter or empty frontmatter ("---\n---\n").
            return false;
        }
        String frontmatter = normalized.substring(4, closingLineStart - 1);
        int idMatches = 0;
        int typeMatches = 0;
        int sourceMatches = 0;
        String expectedIdStr = String.valueOf(expectedId);
        for (String rawLine : frontmatter.split("\n", -1)) {
            if (rawLine.isEmpty()) continue;
            // Any leading whitespace belongs to a nested mapping, sequence, or block scalar.
            char first = rawLine.charAt(0);
            if (first == ' ' || first == '\t' || first == '#') continue;
            int colon = rawLine.indexOf(':');
            if (colon <= 0) continue;
            String rawKey = rawLine.substring(0, colon).trim();
            String key = unquoteSimpleYaml(rawKey);
            String value = rawLine.substring(colon + 1).trim();
            if ("id".equals(key)) {
                if (!expectedIdStr.equals(unquoteSimpleYaml(value))) return false;
                idMatches++;
            } else if ("type".equals(key)) {
                if (!expectedKind.equals(unquoteSimpleYaml(value))) return false;
                typeMatches++;
            } else if ("source".equals(key)) {
                if (!"VoxFlow".equals(unquoteSimpleYaml(value))) return false;
                sourceMatches++;
            }
        }
        return idMatches == 1 && typeMatches == 1 && sourceMatches == 1;
    }

    /** True when the document starts with YAML frontmatter that closes within {@code headerText}. */
    static boolean hasCompleteFrontmatter(String headerText, boolean truncated) {
        if (headerText == null) return false;
        String normalized = headerText.replace("\r\n", "\n");
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }
        if (!normalized.startsWith("---\n")) return false;
        return findFrontmatterClosing(normalized, truncated) >= 4;
    }

    /**
     * Returns the character index of the closing {@code ---} line inside {@code normalized},
     * or {@code -1} if absent. When {@code truncated} is true, a closing delimiter at the
     * very end of the buffer without a trailing newline is rejected because the unread bytes
     * might continue the line (e.g. {@code ---more: value}).
     */
    private static int findFrontmatterClosing(String normalized, boolean truncated) {
        int pos = 4;
        while (pos <= normalized.length()) {
            int lineEnd = normalized.indexOf('\n', pos);
            if (lineEnd < 0) {
                if (!truncated && "---".equals(normalized.substring(pos))) {
                    return pos;
                }
                break;
            }
            if ("---".equals(normalized.substring(pos, lineEnd))) {
                return pos;
            }
            pos = lineEnd + 1;
        }
        return -1;
    }

    private static String unquoteSimpleYaml(String value) {
        if (value == null) return "";
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /** Formats any {@link JournalEntry} as a standalone Markdown document with YAML frontmatter. */
    static String formatEntry(JournalEntry entry) {
        if (entry == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        if (entry.id > 0) {
            sb.append("id: ").append(entry.id).append('\n');
        }
        sb.append("type: ").append(entry.kind == null ? JournalEntry.KIND_NOTE : entry.kind).append('\n');
        sb.append("title: ").append(yamlQuote(entry.title)).append('\n');
        if (entry.createdAt > 0) {
            sb.append("created: ").append(formatIsoTimestamp(entry.createdAt)).append('\n');
        }
        if (entry.updatedAt > 0) {
            sb.append("updated: ").append(formatIsoTimestamp(entry.updatedAt)).append('\n');
        }
        if (entry.isRecording()) {
            if (entry.durationMs > 0) {
                sb.append("duration: ").append(yamlQuote(RecorderMark.formatTime(entry.durationMs))).append('\n');
            }
            if (entry.modelName != null && !entry.modelName.isEmpty()) {
                sb.append("model: ").append(yamlQuote(entry.modelName)).append('\n');
            }
            if (entry.audioPath != null && !entry.audioPath.isEmpty()) {
                sb.append("audio: ").append(yamlQuote(entry.audioPath)).append('\n');
            }
            if (entry.summaryTemplate != null && !entry.summaryTemplate.isEmpty()) {
                sb.append("summary_template: ").append(yamlQuote(entry.summaryTemplate)).append('\n');
            }
            List<SpeakerMatcher.RecordingSpeaker> spks =
                    SpeakerMatcher.decodeRecordingSpeakers(entry.speakersJson);
            if (!spks.isEmpty()) {
                sb.append("speakers: [");
                for (int i = 0; i < spks.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(yamlQuote(spks.get(i).name));
                }
                sb.append("]\n");
            }
        } else if (entry.isDialogue()) {
            if (entry.langA != null && !entry.langA.isEmpty()
                    && entry.langB != null && !entry.langB.isEmpty()) {
                sb.append("languages: [").append(yamlQuote(entry.langA))
                        .append(", ").append(yamlQuote(entry.langB)).append("]\n");
            }
            sb.append("turns: ").append(entry.turnCount).append('\n');
        }
        sb.append("source: VoxFlow\n");
        sb.append("---\n\n");

        if (entry.title != null && !entry.title.trim().isEmpty()) {
            sb.append("# ").append(entry.title.trim()).append("\n\n");
        }

        if (entry.isRecording()) {
            boolean hasSection = false;
            if (entry.summary != null && !entry.summary.trim().isEmpty()) {
                sb.append("## Конспект ИИ\n\n").append(entry.summary.trim()).append("\n\n");
                hasSection = true;
            }
            List<RecordingTasks.TaskItem> tasks = RecordingTasks.decode(entry.tasksJson);
            if (!tasks.isEmpty()) {
                sb.append("## Задачи\n\n").append(RecordingTasks.formatAsMarkdown(tasks)).append("\n\n");
                hasSection = true;
            }
            List<RecorderMark> marks = RecorderMark.decodeList(entry.marksJson);
            if (!marks.isEmpty()) {
                sb.append("## Метки\n\n");
                for (RecorderMark m : marks) {
                    sb.append("- [").append(RecorderMark.formatTime(m.timeMs)).append("]");
                    if (m.label != null && !m.label.trim().isEmpty()) {
                        sb.append(' ').append(m.label.trim());
                    }
                    sb.append('\n');
                }
                sb.append('\n');
                hasSection = true;
            }
            if (entry.body != null && !entry.body.trim().isEmpty()) {
                sb.append("## Расшифровка\n\n").append(entry.body.trim()).append('\n');
                hasSection = true;
            }
            if (!hasSection) {
                sb.append('\n');
            }
        } else if (entry.isDialogue()) {
            List<DialogueTurn> turns = entry.parseTurns();
            for (DialogueTurn turn : turns) {
                String src = DialogueSettings.shortCode(turn.sourceLang);
                String tgt = DialogueSettings.shortCode(turn.targetLang);
                sb.append("**").append(src).append(" -> ").append(tgt).append(":** ")
                        .append(turn.originalText == null ? "" : turn.originalText.trim())
                        .append('\n');
                if (turn.hasTranslation()) {
                    sb.append("> ").append(turn.translatedText.trim().replace("\n", "\n> ")).append('\n');
                }
                sb.append('\n');
            }
        } else {
            if (entry.body != null && !entry.body.trim().isEmpty()) {
                sb.append(entry.body.trim()).append('\n');
            }
        }
        return sb.toString();
    }

    /** Strips raw Markdown syntax for clean 1-2 line previews in list cards. */
    static String stripForPreview(String markdown) {
        if (markdown == null || markdown.isEmpty()) return "";
        String s = CODE_FENCE.matcher(markdown).replaceAll("");
        s = IMAGE_MD.matcher(s).replaceAll("$1");
        s = LINK_MD.matcher(s).replaceAll("$1");
        s = HEADING_PREFIX.matcher(s).replaceAll("");
        s = QUOTE_PREFIX.matcher(s).replaceAll("");
        s = s.replaceAll("(?m)^\\s*[-*+]\\s+\\[[xX]\\]\\s+", "\u2611 ");
        s = s.replaceAll("(?m)^\\s*[-*+]\\s+\\[ \\]\\s+", "\u2610 ");
        s = s.replaceAll("(?m)^\\s*[-*+]\\s+", "\u2022 ");
        s = s.replace("**", "").replace("__", "").replace("~~", "").replace("`", "");
        // Remove single * used for emphasis without breaking multiplication signs
        s = s.replaceAll("(?<!\\w)\\*([^*\\n]+)\\*(?!\\w)", "$1");
        s = s.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        return s;
    }

    /**
     * Toggles the {@code taskIndex}-th (0-based) GFM task list item ({@code - [ ]} <-> {@code - [x]})
     * in {@code markdown}, ignoring fenced code blocks.
     *
     * @return updated Markdown, or the original string if {@code taskIndex} was out of range.
     */
    static String toggleTaskCheckbox(String markdown, int taskIndex) {
        if (markdown == null || markdown.isEmpty() || taskIndex < 0) return markdown;
        String[] lines = markdown.split("\n", -1);
        boolean inFence = false;
        String fenceChar = null;
        int seen = 0;
        boolean changed = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                String marker = trimmed.substring(0, 3);
                if (!inFence) {
                    inFence = true;
                    fenceChar = marker;
                } else if (marker.equals(fenceChar)) {
                    inFence = false;
                    fenceChar = null;
                }
                continue;
            }
            if (inFence) continue;

            Matcher m = TASK_LINE.matcher(line);
            if (m.matches()) {
                if (seen == taskIndex) {
                    boolean wasChecked = !" ".equals(m.group(2));
                    lines[i] = m.group(1) + (wasChecked ? " " : "x") + m.group(3);
                    changed = true;
                    break;
                }
                seen++;
            }
        }
        if (!changed) return markdown;
        StringBuilder out = new StringBuilder(markdown.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            out.append(lines[i]);
        }
        return out.toString();
    }

    /**
     * Applies a Markdown toolbar formatting action to {@code text} at {@code [selStart, selEnd]}.
     */
    static EditResult applyFormatEdit(String text, int selStart, int selEnd, FormatAction action) {
        String safe = text == null ? "" : text;
        int start = Math.max(0, Math.min(selStart, safe.length()));
        int end = Math.max(start, Math.min(selEnd, safe.length()));

        switch (action) {
            case BOLD:
                return wrapInline(safe, start, end, "**", "**");
            case ITALIC:
                return wrapInline(safe, start, end, "*", "*");
            case STRIKE:
                return wrapInline(safe, start, end, "~~", "~~");
            case CODE: {
                String selected = safe.substring(start, end);
                if (selected.contains("\n")) {
                    return wrapInline(safe, start, end, "```\n", "\n```");
                }
                return wrapInline(safe, start, end, "`", "`");
            }
            case H2:
                return toggleLinePrefix(safe, start, end, "## ");
            case BULLET:
                return toggleLinePrefix(safe, start, end, "- ");
            case CHECKLIST:
                return toggleLinePrefix(safe, start, end, "- [ ] ");
            case QUOTE:
                return toggleLinePrefix(safe, start, end, "> ");
            default:
                return new EditResult(safe, start, end);
        }
    }

    private static EditResult wrapInline(String text, int start, int end, String left, String right) {
        String selected = text.substring(start, end);
        // Unwrap if selection is already wrapped with the same tokens
        if (start >= left.length()
                && end + right.length() <= text.length()
                && text.startsWith(left, start - left.length())
                && text.startsWith(right, end)) {
            String next = text.substring(0, start - left.length())
                    + selected
                    + text.substring(end + right.length());
            return new EditResult(next, start - left.length(), end - left.length());
        }
        String next = text.substring(0, start) + left + selected + right + text.substring(end);
        if (start == end) {
            int caret = start + left.length();
            return new EditResult(next, caret, caret);
        }
        return new EditResult(next, start + left.length(), end + left.length());
    }

    private static EditResult toggleLinePrefix(String text, int start, int end, String prefix) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1));
        lineStart = (lineStart < 0) ? 0 : lineStart + 1;
        int lineEnd = text.indexOf('\n', end);
        if (lineEnd < 0) lineEnd = text.length();

        String block = text.substring(lineStart, lineEnd);
        String[] lines = block.split("\n", -1);
        boolean allPrefixed = true;
        for (String line : lines) {
            if (!line.startsWith(prefix)) {
                allPrefixed = false;
                break;
            }
        }
        StringBuilder replaced = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) replaced.append('\n');
            if (allPrefixed) {
                replaced.append(lines[i].substring(prefix.length()));
            } else {
                replaced.append(prefix).append(lines[i]);
            }
        }
        String next = text.substring(0, lineStart) + replaced + text.substring(lineEnd);
        int delta = replaced.length() - block.length();
        int nextStart = Math.max(lineStart, start + (lines.length == 1 ? delta : 0));
        int nextEnd = Math.max(nextStart, end + delta);
        return new EditResult(next, nextStart, nextEnd);
    }

    private static String yamlQuote(String raw) {
        String s = raw == null ? "" : raw.replace("\r", " ").replace("\n", " ").trim();
        String escaped = s.replace("\\", "\\\\").replace("\"", "\\\"");
        return "\"" + escaped + "\"";
    }

    private static String formatIsoTimestamp(long epochMs) {
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US);
        return iso.format(new Date(epochMs));
    }
}
