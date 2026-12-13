package dev.voxflow.app;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.Editable;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.URLSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.EditText;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;

import com.google.android.material.color.MaterialColors;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.noties.markwon.AbstractMarkwonPlugin;
import io.noties.markwon.Markwon;
import io.noties.markwon.core.MarkwonTheme;
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin;
import io.noties.markwon.ext.tables.TablePlugin;
import io.noties.markwon.ext.tasklist.TaskListPlugin;
import io.noties.markwon.ext.tasklist.TaskListSpan;

/**
 * Native Android Markdown renderer and interaction helper built on Markwon 4.6.2.
 * Supports CommonMark, GFM tables, strikethrough, interactive task-list checkboxes,
 * clickable recording timestamps, Markdown toolbar edits, and {@code .md} file sharing.
 */
final class VoxFlowMarkdown {
    interface OnMarkdownChangedListener {
        void onMarkdownChanged(String updatedMarkdown);
    }

    interface OnTimestampClickListener {
        void onTimestampClick(long timeMs);
    }

    private static final Pattern TIMESTAMP_PATTERN = Pattern.compile("\\[(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\]");
    private static final Pattern BOLD_SPEAKER_PATTERN = Pattern.compile("\\*\\*([^\\*\\n]{1,60}:)\\*\\*");

    /** Marker span storing the target millisecond offset for clickable {@code [MM:SS]} badges in Markdown. */
    static final class TimestampMarkerSpan {
        final long timeMs;

        TimestampMarkerSpan(long timeMs) {
            this.timeMs = timeMs;
        }
    }

    private VoxFlowMarkdown() {}

    static Markwon create(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        int accent = context.getColor(R.color.md_primary);
        int checkedFill = context.getColor(R.color.md_primary_container);
        int checkMark = context.getColor(R.color.md_on_primary_container);
        int outline = MaterialColors.getColor(
                context, com.google.android.material.R.attr.colorOutline, 0xFF777B84);
        int codeBg = MaterialColors.getColor(
                context, com.google.android.material.R.attr.colorSurfaceContainerHighest, 0xFF23272F);
        int codeFg = MaterialColors.getColor(
                context, com.google.android.material.R.attr.colorOnSurface, 0xFFEAECEF);
        int divider = MaterialColors.getColor(
                context, com.google.android.material.R.attr.colorOutlineVariant, 0xFF343944);

        return Markwon.builder(context)
                .usePlugin(StrikethroughPlugin.create())
                .usePlugin(TablePlugin.create(context))
                .usePlugin(TaskListPlugin.create(checkedFill, outline, checkMark))
                .usePlugin(new AbstractMarkwonPlugin() {
                    @Override
                    public void configureTheme(@NonNull MarkwonTheme.Builder builder) {
                        builder.linkColor(accent)
                                .blockQuoteColor(accent)
                                .blockQuoteWidth(Math.round(3f * density))
                                .blockMargin(Math.round(14f * density))
                                .codeBackgroundColor(codeBg)
                                .codeBlockBackgroundColor(codeBg)
                                .codeTextColor(codeFg)
                                .codeBlockTextColor(codeFg)
                                .codeBlockMargin(Math.round(10f * density))
                                .headingBreakHeight(0)
                                .thematicBreakColor(divider)
                                .thematicBreakHeight(Math.round(1f * density))
                                .listItemColor(accent);
                    }
                })
                .build();
    }

    /**
     * Renders Markdown into {@code textView}. When {@code onChanged} is provided,
     * tapping any task-list line toggles that checkbox in-place and reports the updated Markdown.
     */
    @SuppressLint("ClickableViewAccessibility")
    static void render(
            Markwon markwon,
            TextView textView,
            String markdown,
            @Nullable OnMarkdownChangedListener onChanged) {
        render(markwon, textView, markdown, onChanged, null);
    }

    /**
     * Renders Markdown into {@code textView} with optional interactive task-list checkboxes
     * and clickable {@code [MM:SS]} / {@code [HH:MM:SS]} chapter timestamps.
     */
    @SuppressLint("ClickableViewAccessibility")
    static void render(
            Markwon markwon,
            TextView textView,
            String markdown,
            @Nullable OnMarkdownChangedListener onChanged,
            @Nullable OnTimestampClickListener onTimestampClick) {
        String source = markdown == null ? "" : markdown;
        textView.setTag(R.id.tag_markdown_source, source);
        markwon.setMarkdown(textView, source);
        if (onTimestampClick != null) {
            applyTimestampSpans(textView);
        }

        if (onChanged == null && onTimestampClick == null) {
            textView.setOnTouchListener(null);
            return;
        }

        final int slop = ViewConfiguration.get(textView.getContext()).getScaledTouchSlop();
        textView.setOnTouchListener(new View.OnTouchListener() {
            private float downX;
            private float downY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (!(v instanceof TextView)) return false;
                TextView tv = (TextView) v;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getX();
                        downY = event.getY();
                        moved = false;
                        return false;
                    case MotionEvent.ACTION_MOVE:
                        if (Math.abs(event.getX() - downX) > slop || Math.abs(event.getY() - downY) > slop) {
                            moved = true;
                        }
                        return false;
                    case MotionEvent.ACTION_UP:
                        if (moved) return false;
                        if (onTimestampClick != null) {
                            long tsMs = findTimestampAt(tv, event.getX(), event.getY());
                            if (tsMs >= 0L) {
                                Haptics.keyTap(tv);
                                onTimestampClick.onTimestampClick(tsMs);
                                return true;
                            }
                        }
                        if (onChanged != null) {
                            int taskIndex = findTaskIndexAt(tv, event.getX(), event.getY());
                            if (taskIndex >= 0) {
                                Object tag = tv.getTag(R.id.tag_markdown_source);
                                String current = tag instanceof String ? (String) tag : "";
                                String updated = JournalMarkdownFormatter.toggleTaskCheckbox(current, taskIndex);
                                if (!updated.equals(current)) {
                                    Haptics.keyTap(tv);
                                    tv.setTag(R.id.tag_markdown_source, updated);
                                    markwon.setMarkdown(tv, updated);
                                    if (onTimestampClick != null) {
                                        applyTimestampSpans(tv);
                                    }
                                    onChanged.onMarkdownChanged(updated);
                                    return true;
                                }
                            }
                        }
                        return false;
                    default:
                        return false;
                }
            }
        });
    }

    /**
     * Highlights {@code [MM:SS]} / {@code [HH:MM:SS]} tokens inside an already-rendered
     * Markdown {@link TextView} and attaches {@link TimestampMarkerSpan} metadata for hit-testing.
     */
    static void applyTimestampSpans(TextView textView) {
        CharSequence existing = textView.getText();
        if (existing == null || existing.length() == 0) return;
        Matcher m = TIMESTAMP_PATTERN.matcher(existing);
        if (!m.find()) return;

        int accent = textView.getContext().getColor(R.color.md_primary);
        SpannableStringBuilder ssb = new SpannableStringBuilder(existing);
        m.reset();
        while (m.find()) {
            long timeMs = parseTimestampMs(m.group(1), m.group(2), m.group(3));
            if (timeMs < 0L) continue;
            int start = m.start();
            int end = m.end();
            ssb.setSpan(new TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new android.text.style.ForegroundColorSpan(accent), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new TimestampMarkerSpan(timeMs), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        textView.setText(ssb);
    }

    /**
     * Returns the millisecond timestamp if {@code (touchX, touchY)} hits a {@link TimestampMarkerSpan}
     * inside {@code tv}, or {@code -1L} otherwise.
     */
    static long findTimestampAt(TextView tv, float touchX, float touchY) {
        CharSequence text = tv.getText();
        Layout layout = tv.getLayout();
        if (!(text instanceof Spanned) || layout == null) return -1L;
        Spanned spanned = (Spanned) text;
        TimestampMarkerSpan[] all = spanned.getSpans(0, spanned.length(), TimestampMarkerSpan.class);
        if (all == null || all.length == 0) return -1L;

        int x = (int) touchX - tv.getTotalPaddingLeft() + tv.getScrollX();
        int y = (int) touchY - tv.getTotalPaddingTop() + tv.getScrollY();
        if (y < 0 || y > layout.getHeight()) return -1L;

        int line = layout.getLineForVertical(y);
        int offset = layout.getOffsetForHorizontal(line, Math.max(0, x));
        int probeStart = Math.max(0, offset - 1);
        int probeEnd = Math.min(spanned.length(), offset + 1);
        TimestampMarkerSpan[] hits = spanned.getSpans(probeStart, probeEnd, TimestampMarkerSpan.class);
        if (hits == null || hits.length == 0) return -1L;

        // Verify horizontal bounds closely so taps far to the right of a short line do not trigger.
        for (TimestampMarkerSpan span : hits) {
            int sStart = spanned.getSpanStart(span);
            int sEnd = spanned.getSpanEnd(span);
            if (sStart < 0 || sEnd <= sStart || layout.getLineForOffset(sStart) != line) continue;
            float leftPx = layout.getPrimaryHorizontal(sStart);
            float rightPx = layout.getPrimaryHorizontal(Math.max(sStart, sEnd - 1))
                    + tv.getPaint().measureText("]");
            float padPx = 10f * tv.getResources().getDisplayMetrics().density;
            if (x >= leftPx - padPx && x <= rightPx + padPx) {
                return span.timeMs;
            }
        }
        return -1L;
    }

    /**
     * Finds the 0-based index of a {@link TaskListSpan} on the tapped line, unless the user
     * directly tapped a hyperlink inside that line.
     */
    static int findTaskIndexAt(TextView tv, float touchX, float touchY) {
        CharSequence text = tv.getText();
        Layout layout = tv.getLayout();
        if (!(text instanceof Spanned) || layout == null) return -1;
        Spanned spanned = (Spanned) text;
        TaskListSpan[] allTasks = spanned.getSpans(0, spanned.length(), TaskListSpan.class);
        if (allTasks == null || allTasks.length == 0) return -1;

        int x = (int) touchX - tv.getTotalPaddingLeft() + tv.getScrollX();
        int y = (int) touchY - tv.getTotalPaddingTop() + tv.getScrollY();
        if (y < 0 || y > layout.getHeight()) return -1;

        int line = layout.getLineForVertical(y);
        int lineStart = layout.getLineStart(line);
        int lineEnd = layout.getLineEnd(line);

        // If user tapped directly on a URL link, let the link handler handle it.
        int offset = layout.getOffsetForHorizontal(line, Math.max(0, x));
        URLSpan[] urls = spanned.getSpans(offset, offset, URLSpan.class);
        if (urls != null && urls.length > 0 && x > Math.round(40 * tv.getResources().getDisplayMetrics().density)) {
            return -1;
        }

        // Match any task span intersecting the tapped line (supports wrapped multi-line tasks too).
        for (int i = 0; i < allTasks.length; i++) {
            int spanStart = spanned.getSpanStart(allTasks[i]);
            int spanEnd = spanned.getSpanEnd(allTasks[i]);
            if (spanStart <= lineEnd && spanEnd >= lineStart) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Renders a recording transcript with clickable {@code [MM:SS]} / {@code [HH:MM:SS]} timestamps
     * that seek the embedded audio player when tapped.
     */
    static void renderTranscriptWithTimestamps(
            TextView textView,
            String transcript,
            @Nullable OnTimestampClickListener listener) {
        String source = transcript == null ? "" : transcript;
        if (source.isEmpty()) {
            textView.setText("");
            return;
        }
        int accent = textView.getContext().getColor(R.color.md_primary);
        // Strip Markdown ** around speaker labels and bold them cleanly.
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        Matcher sm = BOLD_SPEAKER_PATTERN.matcher(source);
        int cursor = 0;
        while (sm.find()) {
            ssb.append(source, cursor, sm.start());
            int spanStart = ssb.length();
            ssb.append(sm.group(1));
            ssb.setSpan(new StyleSpan(Typeface.BOLD), spanStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            cursor = sm.end();
        }
        ssb.append(source, cursor, source.length());

        Matcher m = TIMESTAMP_PATTERN.matcher(ssb.toString());
        boolean foundAny = false;
        while (m.find()) {
            long timeMs = parseTimestampMs(m.group(1), m.group(2), m.group(3));
            if (timeMs < 0) continue;
            foundAny = true;
            final long seekMs = timeMs;
            ClickableSpan span = new ClickableSpan() {
                @Override
                public void onClick(@NonNull View widget) {
                    if (listener != null) {
                        Haptics.keyTap(widget);
                        listener.onTimestampClick(seekMs);
                    }
                }

                @Override
                public void updateDrawState(@NonNull TextPaint ds) {
                    ds.setColor(accent);
                    ds.setUnderlineText(false);
                }
            };
            ssb.setSpan(new TypefaceSpan("monospace"), m.start(), m.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new StyleSpan(Typeface.BOLD), m.start(), m.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(span, m.start(), m.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        textView.setText(ssb);
        if (foundAny && listener != null) {
            textView.setMovementMethod(LinkMovementMethod.getInstance());
        }
    }

    static long parseTimestampMs(String p1, String p2, @Nullable String p3) {
        try {
            long a = Long.parseLong(p1);
            long b = Long.parseLong(p2);
            if (p3 != null) {
                long c = Long.parseLong(p3);
                return (a * 3600L + b * 60L + c) * 1000L;
            }
            return (a * 60L + b) * 1000L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** Applies a Markdown formatting action to an {@link EditText} preserving cursor/selection. */
    static void applyFormatToEditText(EditText editText, JournalMarkdownFormatter.FormatAction action) {
        if (editText == null) return;
        Editable editable = editText.getText();
        String current = editable == null ? "" : editable.toString();
        int selStart = Math.max(0, editText.getSelectionStart());
        int selEnd = Math.max(0, editText.getSelectionEnd());
        if (selStart > selEnd) {
            int tmp = selStart;
            selStart = selEnd;
            selEnd = tmp;
        }
        JournalMarkdownFormatter.EditResult res =
                JournalMarkdownFormatter.applyFormatEdit(current, selStart, selEnd, action);
        editText.setText(res.text);
        int s = Math.max(0, Math.min(res.selectionStart, res.text.length()));
        int e = Math.max(s, Math.min(res.selectionEnd, res.text.length()));
        editText.setSelection(s, e);
        Haptics.keyTap(editText);
    }

    /** Writes {@code entry} as a UTF-8 {@code .md} file in app cache and launches Android share sheet. */
    static boolean shareAsMarkdownFile(Context context, JournalEntry entry, String chooserTitle) {
        if (entry == null) return false;
        return shareCustomMarkdownFile(context, entry, JournalMarkdownFormatter.formatEntry(entry), chooserTitle);
    }

    /** Shares custom/selective Markdown content as a {@code .md} file via {@link FileProvider}. */
    static boolean shareCustomMarkdownFile(Context context, JournalEntry entry,
                                           String markdownContent, String chooserTitle) {
        if (entry == null || markdownContent == null || markdownContent.trim().isEmpty()) return false;
        File dir = new File(context.getCacheDir(), "md_share");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        String fileName = JournalMarkdownFormatter.buildFileName(entry);
        File outFile = new File(dir, fileName);
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            fos.write(markdownContent.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return false;
        }
        Uri uri = FileProvider.getUriForFile(
                context, context.getPackageName() + ".fileprovider", outFile);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/markdown");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_SUBJECT, entry.title);
        send.setClipData(ClipData.newRawUri(fileName, uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        context.startActivity(Intent.createChooser(send, chooserTitle));
        return true;
    }

    /** Shares a recorded or imported audio file via {@link FileProvider} with its actual extension and MIME type. */
    static boolean shareAudioFile(Context context, JournalEntry entry, @Nullable File audioFile, String chooserTitle) {
        if (entry == null || audioFile == null || !audioFile.exists() || audioFile.length() <= 0L) {
            return false;
        }
        try {
            String displayName = JournalMarkdownFormatter.buildAudioFileName(entry);
            Uri uri = FileProvider.getUriForFile(
                    context, context.getPackageName() + ".fileprovider", audioFile, displayName);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(audioMimeTypeFor(displayName));
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, entry.title);
            send.setClipData(ClipData.newRawUri(displayName, uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(Intent.createChooser(send, chooserTitle));
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String audioExtensionFor(String fileName) {
        if (fileName == null) return ".m4a";
        int dot = fileName.lastIndexOf('.');
        if (dot >= 0 && dot < fileName.length() - 1) {
            return fileName.substring(dot).toLowerCase(java.util.Locale.ROOT);
        }
        return ".m4a";
    }

    static String audioMimeTypeFor(String fileName) {
        String ext = audioExtensionFor(fileName);
        switch (ext) {
            case ".mp3": return "audio/mpeg";
            case ".wav": return "audio/wav";
            case ".ogg":
            case ".opus": return "audio/ogg";
            case ".flac": return "audio/flac";
            case ".aac": return "audio/aac";
            case ".webm": return "audio/webm";
            case ".3gp": return "audio/3gpp";
            case ".m4a":
            case ".mp4": return "audio/mp4";
            default: return "audio/*";
        }
    }
}
