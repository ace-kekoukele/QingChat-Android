package com.qingchat.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 已完成的助手回复排版：纯原生、轻量 Markdown 渲染。
 *
 * <p>支持标题、**粗体**、列表、行内代码、围栏代码块（语言 + 独立复制 + 横向滚动）、
 * 引用、http/https 链接。不执行代码、不加载远程资源；链接只在点击后交给系统浏览器。</p>
 */
public final class ReplyView {

    private static final float BODY_SP = 16f;
    private static final float CODE_SP = 13.5f;
    private static final float BODY_LINE = 1.45f;
    private static final float HEADING_LINE = 1.32f;
    private static final float CODE_LINE = 1.38f;

    private static final int CODE_BG = 0xFFF7F8FA;
    private static final int INLINE_CODE_BG = 0xFFF0F2F5;
    private static final int QUOTE_BAR = 0xFFC5D0F5;
    private static final int LINK_COLOR = Ui.ACCENT;
    private static final int SELECTION_COLOR = Ui.blend(Ui.ACCENT, 0x33);

    private static final int MAX_QUOTE_DEPTH = 6;
    private static final int MAX_INLINE_DEPTH = 8;
    private static final int MAX_LIST_LEVEL = 5;
    private static final int LIST_INDENT_DP = 14;

    private ReplyView() {
    }

    /**
     * 构建一条已完成助手回复的排版视图。返回的 View 宽度为 MATCH_PARENT、高度为
     * WRAP_CONTENT，可直接加入竖向 LinearLayout。
     *
     * @param markdown 原始 Markdown 文本
     * @param copy     点击代码块“复制”时回调，入参为不含围栏的原始代码；可为 null
     */
    public static View build(Context context, String markdown, Consumer<String> copy) {
        LinearLayout root = Ui.column(context);
        root.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (markdown == null || markdown.isEmpty()) return root;

        String src = normalizeNewlines(markdown);
        String[] lines = src.split("\n", -1);
        renderBlocks(context, lines, root, copy, 0, Ui.TEXT);
        trimBottomMargin(root);
        return root;
    }

    // ---------------------------------------------------------------------
    // 块级解析
    // ---------------------------------------------------------------------

    private static void renderBlocks(Context c, String[] lines, LinearLayout parent,
                                     Consumer<String> copy, int quoteDepth, int textColor) {
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            if (isBlank(line)) {
                i++;
                continue;
            }

            Fence fence = parseFenceOpen(line);
            if (fence != null) {
                StringBuilder code = new StringBuilder();
                int j = i + 1;
                boolean closed = false;
                while (j < lines.length) {
                    if (isFenceClose(lines[j], fence)) {
                        closed = true;
                        break;
                    }
                    if (j > i + 1) code.append('\n');
                    code.append(lines[j]);
                    j++;
                }
                addCodeBlock(c, parent, code.toString(), fence.language, copy);
                i = closed ? j + 1 : j;
                continue;
            }

            int heading = headingLevel(line);
            if (heading > 0) {
                String text = headingText(line, heading);
                if (!text.isEmpty()) addHeading(c, parent, text, heading, textColor);
                i++;
                continue;
            }

            if (isHorizontalRule(line)) {
                addHorizontalRule(c, parent);
                i++;
                continue;
            }

            if (isQuoteLine(line)) {
                int j = i;
                while (j < lines.length && isQuoteLine(lines[j])) j++;
                String[] inner = new String[j - i];
                for (int k = i; k < j; k++) inner[k - i] = stripQuote(lines[k]);
                int from = 0;
                int to = inner.length;
                while (from < to && isBlank(inner[from])) from++;
                while (to > from && isBlank(inner[to - 1])) to--;
                if (to > from) {
                    if (quoteDepth >= MAX_QUOTE_DEPTH) {
                        addParagraph(c, parent, joinLines(inner, from, to), textColor);
                    } else {
                        addQuote(c, parent, inner, from, to, copy, quoteDepth + 1);
                    }
                }
                i = j;
                continue;
            }

            if (parseListMarker(line) != null) {
                i = renderList(c, lines, i, parent, copy, textColor);
                continue;
            }

            int j = i + 1;
            while (j < lines.length && !isBlank(lines[j]) && !isBlockStart(lines[j], true)) j++;
            addParagraph(c, parent, joinLines(lines, i, j), textColor);
            i = j;
        }
    }

    private static void addParagraph(Context c, LinearLayout parent, String raw, int color) {
        if (raw.isEmpty()) return;
        InlineText in = parseInline(raw, color);
        TextView tv = createRichText(c, in, BODY_SP, color, false, BODY_LINE);
        addBlock(c, parent, tv, 10);
    }

    private static void addHeading(Context c, LinearLayout parent, String text, int level, int color) {
        float sp;
        switch (level) {
            case 1:
                sp = 21f;
                break;
            case 2:
                sp = 19f;
                break;
            case 3:
                sp = 17.5f;
                break;
            case 4:
                sp = 16.5f;
                break;
            case 5:
                sp = 16f;
                break;
            default:
                sp = 15.5f;
                break;
        }
        InlineText in = parseInline(text, color);
        TextView tv = createRichText(c, in, sp, color, true, HEADING_LINE);
        addBlock(c, parent, tv, 6);
    }

    private static void addHorizontalRule(Context c, LinearLayout parent) {
        View line = new View(c);
        line.setBackgroundColor(Ui.DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(c, 1)));
        lp.topMargin = Ui.dp(c, 2);
        lp.bottomMargin = Ui.dp(c, 12);
        parent.addView(line, lp);
    }

    private static void addQuote(Context c, LinearLayout parent, String[] lines, int from, int to,
                                 Consumer<String> copy, int quoteDepth) {
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);

        View bar = new View(c);
        bar.setBackground(Ui.roundRect(c, QUOTE_BAR, 2));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                Ui.dp(c, 3), ViewGroup.LayoutParams.MATCH_PARENT);
        barLp.topMargin = Ui.dp(c, 2);
        barLp.bottomMargin = Ui.dp(c, 2);
        row.addView(bar, barLp);

        LinearLayout inner = Ui.column(c);
        LinearLayout.LayoutParams innerLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        innerLp.leftMargin = Ui.dp(c, 10);
        row.addView(inner, innerLp);

        String[] innerLines = new String[to - from];
        System.arraycopy(lines, from, innerLines, 0, to - from);
        renderBlocks(c, innerLines, inner, copy, quoteDepth, Ui.TEXT_SECONDARY);
        trimBottomMargin(inner);
        if (inner.getChildCount() == 0) return;
        addBlock(c, parent, row, 10);
    }

    private static void addCodeBlock(Context c, LinearLayout parent, final String code,
                                     String language, final Consumer<String> copy) {
        LinearLayout box = Ui.column(c);
        box.setBackground(Ui.roundRectStroke(c, CODE_BG, 12, Ui.DIVIDER, 1));

        LinearLayout header = Ui.row(c);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(Ui.dp(c, 12), Ui.dp(c, 5), Ui.dp(c, 8), Ui.dp(c, 5));

        String label = language == null || language.isEmpty() ? "代码" : language;
        TextView langView = new TextView(c);
        langView.setText(label);
        langView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        langView.setTextColor(Ui.TEXT_SECONDARY);
        langView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        langView.setSingleLine(true);
        langView.setEllipsize(TextUtils.TruncateAt.END);
        langView.setIncludeFontPadding(false);
        header.addView(langView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView copyButton = new TextView(c);
        copyButton.setText("复制");
        copyButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        copyButton.setTextColor(Ui.ACCENT);
        copyButton.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        copyButton.setGravity(Gravity.CENTER);
        copyButton.setSingleLine(true);
        copyButton.setIncludeFontPadding(false);
        copyButton.setPadding(Ui.dp(c, 12), Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 6));
        copyButton.setMinHeight(Ui.dp(c, 36));
        copyButton.setMinWidth(Ui.dp(c, 52));
        copyButton.setBackground(Ui.rippleRound(c, Ui.ACCENT_SOFT, 8));
        copyButton.setClickable(true);
        copyButton.setFocusable(true);
        copyButton.setContentDescription("复制代码");
        copyButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (copy != null) copy.accept(code);
            }
        });
        header.addView(copyButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(c);
        divider.setBackgroundColor(Ui.DIVIDER);
        box.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(c, 1))));

        HorizontalScrollView scroll = new HorizontalScrollView(c);
        scroll.setFillViewport(true);
        scroll.setHorizontalScrollBarEnabled(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        TextView codeView = new TextView(c);
        codeView.setText(code);
        codeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, CODE_SP);
        codeView.setTextColor(Ui.TEXT);
        codeView.setTypeface(Typeface.MONOSPACE);
        codeView.setLineSpacing(0f, CODE_LINE);
        codeView.setHorizontallyScrolling(true);
        codeView.setTextIsSelectable(true);
        codeView.setHighlightColor(SELECTION_COLOR);
        codeView.setPadding(Ui.dp(c, 12), Ui.dp(c, 10), Ui.dp(c, 12), Ui.dp(c, 12));
        codeView.setIncludeFontPadding(false);
        scroll.addView(codeView, new HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addBlock(c, parent, box, 10);
    }

    // ---------------------------------------------------------------------
    // 列表
    // ---------------------------------------------------------------------

    private static int renderList(Context c, String[] lines, int start, LinearLayout parent,
                                  Consumer<String> copy, int textColor) {
        List<ListItem> items = new ArrayList<>();
        int baseIndent = -1;
        int[] indents = new int[MAX_LIST_LEVEL + 1];
        int level = 0;
        int currentContentIndent = 0;
        ListItem current = null;
        int i = start;

        while (i < lines.length) {
            String line = lines[i];
            if (isBlank(line)) {
                int next = i + 1;
                while (next < lines.length && isBlank(lines[next])) next++;
                if (next >= lines.length) break;
                ListMarker nm = parseListMarker(lines[next]);
                if (nm != null) {
                    i = next;
                    continue;
                }
                if (current != null && !isNonListBlockStart(lines[next])
                        && leadingIndentCols(lines[next]) >= currentContentIndent) {
                    if (current.text.length() > 0) current.text.append('\n');
                    current.text.append(stripIndentCols(lines[next], currentContentIndent));
                    i = next + 1;
                    continue;
                }
                break;
            }

            ListMarker m = parseListMarker(line);
            if (m != null) {
                if (baseIndent < 0) {
                    baseIndent = m.indent;
                    indents[0] = m.indent;
                    level = 0;
                } else if (m.indent < baseIndent) {
                    break;
                } else if (m.indent > indents[level]) {
                    if (level < MAX_LIST_LEVEL) {
                        level++;
                        indents[level] = m.indent;
                    }
                } else if (m.indent < indents[level]) {
                    while (level > 0 && m.indent < indents[level]) level--;
                    if (m.indent > indents[level] && level < MAX_LIST_LEVEL) {
                        level++;
                        indents[level] = m.indent;
                    }
                }
                ListItem item = new ListItem();
                item.ordered = m.ordered;
                item.markerText = m.markerText;
                item.level = level;
                item.text.append(m.rest);
                items.add(item);
                current = item;
                currentContentIndent = m.contentIndent;
                i++;
                continue;
            }

            if (isNonListBlockStart(line)) break;
            if (current == null) break;
            int lead = leadingIndentCols(line);
            String cont;
            if (lead >= currentContentIndent) {
                cont = stripIndentCols(line, currentContentIndent);
            } else if (lead > 0) {
                cont = stripIndentCols(line, lead);
            } else {
                cont = line;
            }
            if (current.text.length() > 0) current.text.append('\n');
            current.text.append(cont);
            i++;
        }

        if (items.isEmpty()) return start + 1;

        LinearLayout list = Ui.column(c);
        for (ListItem item : items) {
            LinearLayout row = Ui.row(c);
            row.setGravity(Gravity.TOP);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.leftMargin = Math.min(item.level, MAX_LIST_LEVEL) * Ui.dp(c, LIST_INDENT_DP);
            rowLp.bottomMargin = Ui.dp(c, 5);

            TextView marker = new TextView(c);
            marker.setText(item.ordered ? item.markerText : bulletFor(item.level));
            marker.setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP);
            marker.setTextColor(Ui.TEXT_SECONDARY);
            marker.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            marker.setLineSpacing(0f, BODY_LINE);
            marker.setGravity(Gravity.TOP | Gravity.END);
            marker.setPadding(0, 0, 0, 0);
            marker.setMinWidth(Ui.dp(c, 22));
            LinearLayout.LayoutParams markerLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            markerLp.rightMargin = Ui.dp(c, 6);
            row.addView(marker, markerLp);

            InlineText in = parseInline(item.text.toString(), textColor);
            TextView content = createRichText(c, in, BODY_SP, textColor, false, BODY_LINE);
            row.addView(content, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            list.addView(row, rowLp);
        }
        trimBottomMargin(list);
        addBlock(c, parent, list, 10);
        return i;
    }

    private static String bulletFor(int level) {
        if (level <= 0) return "•";
        if (level == 1) return "◦";
        return "▪";
    }

    private static ListMarker parseListMarker(String line) {
        int len = line.length();
        int i = 0;
        int cols = 0;
        while (i < len) {
            char ch = line.charAt(i);
            if (ch == ' ') {
                cols++;
                i++;
            } else if (ch == '\t') {
                cols += 4 - (cols % 4);
                i++;
            } else {
                break;
            }
        }
        if (i >= len) return null;
        int markerIndent = cols;
        char first = line.charAt(i);
        boolean ordered;
        int number = 0;
        String markerText;
        if (first == '-' || first == '*' || first == '+') {
            ordered = false;
            i++;
            cols++;
            if (i < len && line.charAt(i) != ' ' && line.charAt(i) != '\t') return null;
            markerText = "";
        } else if (first >= '0' && first <= '9') {
            ordered = true;
            int digitsStart = i;
            while (i < len && i - digitsStart < 3) {
                char ch = line.charAt(i);
                if (ch < '0' || ch > '9') break;
                i++;
                cols++;
            }
            int digitsEnd = i;
            if (digitsEnd == digitsStart) return null;
            // 超过 3 位数字（如 "2024. 年"）不当作列表，避免误解析普通文本。
            if (i < len && line.charAt(i) >= '0' && line.charAt(i) <= '9') return null;
            if (i >= len) return null;
            char delim = line.charAt(i);
            if (delim != '.' && delim != ')') return null;
            i++;
            cols++;
            if (i < len && line.charAt(i) != ' ' && line.charAt(i) != '\t') return null;
            String digits = line.substring(digitsStart, digitsEnd);
            try {
                number = Integer.parseInt(digits);
            } catch (NumberFormatException e) {
                return null;
            }
            markerText = digits + delim;
        } else {
            return null;
        }
        while (i < len) {
            char ch = line.charAt(i);
            if (ch == ' ') {
                cols++;
                i++;
            } else if (ch == '\t') {
                cols += 4 - (cols % 4);
                i++;
            } else {
                break;
            }
        }
        ListMarker m = new ListMarker();
        m.ordered = ordered;
        m.number = number;
        m.markerText = markerText;
        m.indent = markerIndent;
        m.contentIndent = cols;
        m.rest = line.substring(i);
        return m;
    }

    private static int leadingIndentCols(String line) {
        int cols = 0;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == ' ') {
                cols++;
            } else if (ch == '\t') {
                cols += 4 - (cols % 4);
            } else {
                break;
            }
        }
        return cols;
    }

    private static String stripIndentCols(String line, int maxCols) {
        int cols = 0;
        int i = 0;
        while (i < line.length() && cols < maxCols) {
            char ch = line.charAt(i);
            if (ch == ' ') {
                cols++;
                i++;
            } else if (ch == '\t') {
                int add = 4 - (cols % 4);
                i++;
                if (cols + add <= maxCols) {
                    cols += add;
                } else {
                    break;
                }
            } else {
                break;
            }
        }
        return line.substring(i);
    }

    // ---------------------------------------------------------------------
    // 块级语法判断
    // ---------------------------------------------------------------------

    private static boolean isBlank(String line) {
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch != ' ' && ch != '\t') return false;
        }
        return true;
    }

    private static boolean isBlockStart(String line, boolean interruptingParagraph) {
        if (isBlank(line)) return false;
        if (parseFenceOpen(line) != null) return true;
        if (headingLevel(line) > 0) return true;
        if (isHorizontalRule(line)) return true;
        if (isQuoteLine(line)) return true;
        ListMarker m = parseListMarker(line);
        if (m != null) {
            if (!interruptingParagraph) return true;
            return !m.ordered || m.number == 1;
        }
        return false;
    }

    private static boolean isNonListBlockStart(String line) {
        return parseFenceOpen(line) != null
                || headingLevel(line) > 0
                || isHorizontalRule(line)
                || isQuoteLine(line);
    }

    private static Fence parseFenceOpen(String line) {
        int i = 0;
        while (i < line.length() && i < 3 && line.charAt(i) == ' ') i++;
        if (i >= line.length()) return null;
        char ch = line.charAt(i);
        if (ch != '`' && ch != '~') return null;
        int runStart = i;
        while (i < line.length() && line.charAt(i) == ch) i++;
        int runLen = i - runStart;
        if (runLen < 3) return null;
        String info = line.substring(i).trim();
        if (ch == '`' && info.indexOf('`') >= 0) return null;
        String lang = "";
        if (!info.isEmpty()) {
            int sp = 0;
            while (sp < info.length() && !Character.isWhitespace(info.charAt(sp))) sp++;
            lang = sanitizeLanguage(info.substring(0, sp));
        }
        Fence f = new Fence();
        f.ch = ch;
        f.len = runLen;
        f.language = lang;
        return f;
    }

    private static boolean isFenceClose(String line, Fence fence) {
        int i = 0;
        while (i < line.length() && i < 3 && line.charAt(i) == ' ') i++;
        int start = i;
        while (i < line.length() && line.charAt(i) == fence.ch) i++;
        if (i - start < fence.len) return false;
        while (i < line.length()) {
            char ch = line.charAt(i);
            if (ch != ' ' && ch != '\t') return false;
            i++;
        }
        return true;
    }

    private static String sanitizeLanguage(String raw) {
        if (raw == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < raw.length() && b.length() < 24; i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7f) continue;
            b.append(ch);
        }
        return b.toString().trim();
    }

    private static int headingLevel(String line) {
        int i = 0;
        while (i < line.length() && i < 3 && line.charAt(i) == ' ') i++;
        int start = i;
        while (i < line.length() && line.charAt(i) == '#') i++;
        int level = i - start;
        if (level < 1 || level > 6) return 0;
        if (i < line.length()) {
            char next = line.charAt(i);
            if (next != ' ' && next != '\t') return 0;
        }
        return level;
    }

    private static String headingText(String line, int level) {
        int i = 0;
        while (i < line.length() && i < 3 && line.charAt(i) == ' ') i++;
        i += level;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
        String s = line.substring(i);
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) end--;
        s = s.substring(0, end);
        int h = s.length();
        while (h > 0 && s.charAt(h - 1) == '#') h--;
        if (h < s.length()) {
            if (h == 0) {
                s = "";
            } else if (s.charAt(h - 1) == ' ' || s.charAt(h - 1) == '\t') {
                int e = h;
                while (e > 0 && (s.charAt(e - 1) == ' ' || s.charAt(e - 1) == '\t')) e--;
                s = s.substring(0, e);
            }
        }
        return s;
    }

    private static boolean isHorizontalRule(String line) {
        int i = 0;
        while (i < line.length() && i < 3 && line.charAt(i) == ' ') i++;
        if (i >= line.length()) return false;
        char ch = line.charAt(i);
        if (ch != '-' && ch != '*' && ch != '_') return false;
        int count = 0;
        for (int k = i; k < line.length(); k++) {
            char x = line.charAt(k);
            if (x == ch) {
                count++;
            } else if (x != ' ' && x != '\t') {
                return false;
            }
        }
        return count >= 3;
    }

    private static boolean isQuoteLine(String line) {
        int i = 0;
        while (i < line.length() && i < 3 && line.charAt(i) == ' ') i++;
        if (i >= line.length() || line.charAt(i) != '>') return false;
        int next = i + 1;
        if (next >= line.length()) return true;
        char ch = line.charAt(next);
        // 避免把 ">= 5"、">5" 这类普通文本当成引用；中文紧跟在 > 后仍按引用处理。
        return ch == ' ' || ch == '\t' || ch == '>' || ch >= 0x80;
    }

    private static String stripQuote(String line) {
        int i = 0;
        while (i < line.length() && i < 3 && line.charAt(i) == ' ') i++;
        i++;
        if (i < line.length() && line.charAt(i) == ' ') i++;
        return line.substring(i);
    }

    private static String joinLines(String[] lines, int from, int to) {
        if (to <= from) return "";
        if (to - from == 1) return lines[from];
        StringBuilder b = new StringBuilder();
        for (int k = from; k < to; k++) {
            if (k > from) b.append('\n');
            b.append(lines[k]);
        }
        return b.toString();
    }

    // ---------------------------------------------------------------------
    // 行内解析
    // ---------------------------------------------------------------------

    private static InlineText parseInline(String s, int textColor) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        InlineBudget budget = new InlineBudget(Math.max(8192, s.length() * 4));
        boolean hasLink = appendInline(out, s, 0, s.length(), false, true, textColor, 0, budget);
        return new InlineText(out, hasLink);
    }

    private static boolean appendInline(SpannableStringBuilder out, String s, int start, int end,
                                        boolean bold, boolean allowLinks, int textColor, int depth,
                                        InlineBudget budget) {
        boolean hasLink = false;
        int i = start;
        while (i < end) {
            if (budget.left <= 0) {
                out.append(s, i, end);
                break;
            }
            char ch = s.charAt(i);

            if (ch == '\\' && i + 1 < end && isAsciiPunctuation(s.charAt(i + 1))) {
                out.append(s.charAt(i + 1));
                i += 2;
                continue;
            }

            if (ch == '`') {
                int runEnd = i + 1;
                while (runEnd < end && s.charAt(runEnd) == '`') runEnd++;
                int runLen = runEnd - i;
                int close = findClosingBackticks(s, runEnd, end, runLen, budget);
                if (close >= 0) {
                    int spanStart = out.length();
                    out.append(s, runEnd, close);
                    if (out.length() > spanStart) {
                        out.setSpan(new InlineCodeSpan(textColor), spanStart, out.length(),
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                    i = close + runLen;
                } else {
                    out.append(s, i, runEnd);
                    i = runEnd;
                }
                continue;
            }

            if (ch == '!' && allowLinks && i + 1 < end && s.charAt(i + 1) == '[') {
                LinkParse img = parseMarkdownLink(s, i + 1, end, budget);
                if (img != null) {
                    // 图片语法不加载远程资源，也不转成链接，按原文展示。
                    out.append(s, i, img.end);
                    i = img.end;
                    continue;
                }
                out.append('!');
                i++;
                continue;
            }

            if (allowLinks && ch == '[') {
                LinkParse link = parseMarkdownLink(s, i, end, budget);
                if (link != null) {
                    int spanStart = out.length();
                    boolean labelBlank = true;
                    for (int k = link.labelStart; k < link.labelEnd; k++) {
                        if (!Character.isWhitespace(s.charAt(k))) {
                            labelBlank = false;
                            break;
                        }
                    }
                    if (link.labelEnd > link.labelStart && !labelBlank) {
                        boolean nested = appendInline(out, s, link.labelStart, link.labelEnd,
                                bold, false, textColor, depth + 1, budget);
                        if (nested) hasLink = true;
                    }
                    if (out.length() == spanStart) out.append(link.url);
                    if (out.length() > spanStart) {
                        out.setSpan(new SafeLinkSpan(link.url, LINK_COLOR), spanStart, out.length(),
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        hasLink = true;
                    }
                    i = link.end;
                    continue;
                }
                out.append('[');
                i++;
                continue;
            }

            if (allowLinks && ch == '<') {
                int close = -1;
                for (int k = i + 1; k < end; k++) {
                    if (budget.left <= 0) break;
                    budget.left--;
                    char x = s.charAt(k);
                    if (x == '>') {
                        close = k;
                        break;
                    }
                    if (Character.isWhitespace(x) || x == '<') break;
                }
                if (close > i + 1) {
                    String url = s.substring(i + 1, close);
                    if (isSafeHttpUrl(url)) {
                        int spanStart = out.length();
                        out.append(url);
                        out.setSpan(new SafeLinkSpan(url, LINK_COLOR), spanStart, out.length(),
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        hasLink = true;
                        i = close + 1;
                        continue;
                    }
                }
                out.append('<');
                i++;
                continue;
            }

            if (allowLinks && (ch == 'h' || ch == 'H') && startsWithHttpScheme(s, i, end)
                    && (i == start || (!isAsciiAlnum(s.charAt(i - 1)) && s.charAt(i - 1) != '_'))) {
                int urlEnd = scanBareUrlEnd(s, i, end, budget);
                if (urlEnd > i) {
                    String url = s.substring(i, urlEnd);
                    if (isSafeHttpUrl(url)) {
                        int spanStart = out.length();
                        out.append(url);
                        out.setSpan(new SafeLinkSpan(url, LINK_COLOR), spanStart, out.length(),
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        hasLink = true;
                        i = urlEnd;
                        continue;
                    }
                }
            }

            if (!bold && ch == '*' && depth < MAX_INLINE_DEPTH && i + 1 < end
                    && s.charAt(i + 1) == '*') {
                char after = i + 2 < end ? s.charAt(i + 2) : ' ';
                if (i + 2 < end && !Character.isWhitespace(after) && after != '*') {
                    int close = findClosingBold(s, i + 2, end, budget);
                    if (close > i + 2) {
                        int spanStart = out.length();
                        boolean nested = appendInline(out, s, i + 2, close, true, allowLinks,
                                textColor, depth + 1, budget);
                        if (nested) hasLink = true;
                        if (out.length() > spanStart) {
                            out.setSpan(new StyleSpan(Typeface.BOLD), spanStart, out.length(),
                                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        i = close + 2;
                        continue;
                    }
                }
                out.append('*');
                i++;
                continue;
            }

            int next = i + 1;
            while (next < end && !isInlineSpecial(s.charAt(next))) next++;
            out.append(s, i, next);
            i = next;
        }
        return hasLink;
    }

    private static int findClosingBackticks(String s, int from, int end, int runLen,
                                            InlineBudget budget) {
        int j = from;
        while (j < end) {
            if (budget.left <= 0) return -1;
            budget.left--;
            if (s.charAt(j) == '`') {
                int k = j + 1;
                while (k < end && s.charAt(k) == '`') k++;
                if (k - j == runLen) return j;
                j = k;
            } else {
                j++;
            }
        }
        return -1;
    }

    private static int findClosingBold(String s, int from, int end, InlineBudget budget) {
        int j = from;
        while (j + 1 < end) {
            if (budget.left <= 0) return -1;
            budget.left--;
            char c = s.charAt(j);
            if (c == '\\' && j + 1 < end) {
                j += 2;
                continue;
            }
            if (c == '*' && s.charAt(j + 1) == '*') {
                char before = s.charAt(j - 1);
                if (!Character.isWhitespace(before) && before != '*') return j;
            }
            j++;
        }
        return -1;
    }

    private static boolean startsWithHttpScheme(String s, int i, int end) {
        return (i + 7 <= end && s.regionMatches(true, i, "http://", 0, 7))
                || (i + 8 <= end && s.regionMatches(true, i, "https://", 0, 8));
    }

    private static int scanBareUrlEnd(String s, int start, int end, InlineBudget budget) {
        int k = start;
        int openParen = 0;
        int closeParen = 0;
        int openBracket = 0;
        int closeBracket = 0;
        int openBrace = 0;
        int closeBrace = 0;
        while (k < end) {
            if (budget.left <= 0) return -1;
            budget.left--;
            char x = s.charAt(k);
            if (x <= 0x20 || x >= 0x7f) break;
            if (x == '<' || x == '>' || x == '"' || x == '\'' || x == '`' || x == '\\') break;
            if (x == '(') openParen++;
            else if (x == ')') closeParen++;
            else if (x == '[') openBracket++;
            else if (x == ']') closeBracket++;
            else if (x == '{') openBrace++;
            else if (x == '}') closeBrace++;
            k++;
        }
        while (k > start) {
            char last = s.charAt(k - 1);
            if (last == '.' || last == ',' || last == ';' || last == ':' || last == '!'
                    || last == '?') {
                k--;
                continue;
            }
            if (last == ')' && closeParen > openParen) {
                closeParen--;
                k--;
                continue;
            }
            if (last == ']' && closeBracket > openBracket) {
                closeBracket--;
                k--;
                continue;
            }
            if (last == '}' && closeBrace > openBrace) {
                closeBrace--;
                k--;
                continue;
            }
            break;
        }
        return k;
    }

    private static LinkParse parseMarkdownLink(String s, int open, int end, InlineBudget budget) {
        if (open >= end || s.charAt(open) != '[') return null;
        int j = open + 1;
        int bracketDepth = 0;
        int closeBracket = -1;
        while (j < end) {
            if (budget.left <= 0) return null;
            budget.left--;
            char c = s.charAt(j);
            if (c == '\\' && j + 1 < end) {
                j += 2;
                continue;
            }
            if (c == '`') {
                int runEnd = j;
                while (runEnd < end && s.charAt(runEnd) == '`') runEnd++;
                int runLen = runEnd - j;
                int close = findClosingBackticks(s, runEnd, end, runLen, budget);
                j = close >= 0 ? close + runLen : runEnd;
                continue;
            }
            if (c == '[') {
                bracketDepth++;
                j++;
                continue;
            }
            if (c == ']') {
                if (bracketDepth == 0) {
                    closeBracket = j;
                    break;
                }
                bracketDepth--;
                j++;
                continue;
            }
            j++;
        }
        if (closeBracket < 0) return null;
        int p = closeBracket + 1;
        if (p >= end || s.charAt(p) != '(') return null;
        p++;
        while (p < end && (s.charAt(p) == ' ' || s.charAt(p) == '\t')) p++;
        if (p >= end) return null;

        String url;
        if (s.charAt(p) == '<') {
            int uStart = p + 1;
            int q = uStart;
            while (q < end) {
                if (budget.left <= 0) return null;
                budget.left--;
                char c = s.charAt(q);
                if (c == '>') break;
                if (Character.isWhitespace(c) || c == '<') return null;
                q++;
            }
            if (q >= end || s.charAt(q) != '>') return null;
            url = s.substring(uStart, q);
            p = q + 1;
        } else {
            int uStart = p;
            int paren = 0;
            while (p < end) {
                if (budget.left <= 0) return null;
                budget.left--;
                char c = s.charAt(p);
                if (c == '\\' && p + 1 < end && isAsciiPunctuation(s.charAt(p + 1))) {
                    p += 2;
                    continue;
                }
                if (c == '(') {
                    paren++;
                    p++;
                    continue;
                }
                if (c == ')') {
                    if (paren == 0) break;
                    paren--;
                    p++;
                    continue;
                }
                if (Character.isWhitespace(c) || c == '<' || c == '>') break;
                p++;
            }
            if (p == uStart) return null;
            url = s.substring(uStart, p);
        }

        while (p < end && (s.charAt(p) == ' ' || s.charAt(p) == '\t')) p++;
        if (p < end && (s.charAt(p) == '"' || s.charAt(p) == '\'')) {
            char quote = s.charAt(p);
            p++;
            while (p < end && s.charAt(p) != quote) {
                if (budget.left <= 0) return null;
                budget.left--;
                if (s.charAt(p) == '\\' && p + 1 < end) {
                    p += 2;
                } else {
                    p++;
                }
            }
            if (p >= end) return null;
            p++;
            while (p < end && (s.charAt(p) == ' ' || s.charAt(p) == '\t')) p++;
        }
        if (p >= end || s.charAt(p) != ')') return null;
        if (!isSafeHttpUrl(url)) return null;

        LinkParse lp = new LinkParse();
        lp.labelStart = open + 1;
        lp.labelEnd = closeBracket;
        lp.url = url;
        lp.end = p + 1;
        return lp;
    }

    private static boolean isSafeHttpUrl(String url) {
        if (url == null) return false;
        int n = url.length();
        if (n < 8) return false;
        boolean https = url.regionMatches(true, 0, "https://", 0, 8);
        boolean http = !https && url.regionMatches(true, 0, "http://", 0, 7);
        if (!http && !https) return false;
        int hostStart = https ? 8 : 7;
        if (hostStart >= n) return false;
        int hostEnd = hostStart;
        while (hostEnd < n) {
            char c = url.charAt(hostEnd);
            if (c == '/' || c == '?' || c == '#') break;
            if (c <= 0x20 || c == 0x7f) return false;
            hostEnd++;
        }
        if (hostEnd == hostStart) return false;
        for (int i = 0; i < n; i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    private static boolean isAsciiPunctuation(char c) {
        return (c >= '!' && c <= '/') || (c >= ':' && c <= '@')
                || (c >= '[' && c <= '`') || (c >= '{' && c <= '~');
    }

    private static boolean isAsciiAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private static boolean isInlineSpecial(char c) {
        return c == '\\' || c == '`' || c == '*' || c == '[' || c == '!'
                || c == '<' || c == 'h' || c == 'H';
    }

    // ---------------------------------------------------------------------
    // 视图与文本样式
    // ---------------------------------------------------------------------

    private static TextView createRichText(Context c, InlineText in, float sp, int color,
                                           boolean bold, float lineMult) {
        TextView tv = new TextView(c);
        tv.setText(in.text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        tv.setLineSpacing(0f, lineMult);
        tv.setPadding(0, 0, 0, 0);
        tv.setTextIsSelectable(true);
        tv.setHighlightColor(SELECTION_COLOR);
        tv.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
        tv.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        if (in.hasLink) {
            tv.setLinksClickable(true);
            tv.setMovementMethod(LinkMovementMethod.getInstance());
        }
        return tv;
    }

    private static void addBlock(Context c, LinearLayout parent, View child, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(c, bottomDp);
        parent.addView(child, lp);
    }

    private static void trimBottomMargin(LinearLayout parent) {
        int n = parent.getChildCount();
        if (n == 0) return;
        View last = parent.getChildAt(n - 1);
        ViewGroup.LayoutParams raw = last.getLayoutParams();
        if (raw instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) raw;
            if (lp.bottomMargin != 0) {
                lp.bottomMargin = 0;
                last.setLayoutParams(lp);
            }
        }
    }

    private static String normalizeNewlines(String s) {
        if (s.indexOf('\r') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\r') {
                if (i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                b.append('\n');
            } else {
                b.append(ch);
            }
        }
        return b.toString();
    }

    // ---------------------------------------------------------------------
    // 行内 Span 与数据载体
    // ---------------------------------------------------------------------

    private static final class InlineCodeSpan extends MetricAffectingSpan {
        private final int color;

        InlineCodeSpan(int color) {
            this.color = color;
        }

        @Override
        public void updateDrawState(TextPaint ds) {
            ds.setColor(color);
            ds.bgColor = INLINE_CODE_BG;
            ds.setTypeface(Typeface.MONOSPACE);
            ds.setTextSize(ds.getTextSize() * 0.92f);
        }

        @Override
        public void updateMeasureState(TextPaint ds) {
            ds.setTypeface(Typeface.MONOSPACE);
            ds.setTextSize(ds.getTextSize() * 0.92f);
        }
    }

    private static final class SafeLinkSpan extends ClickableSpan {
        private final String url;
        private final int color;

        SafeLinkSpan(String url, int color) {
            this.url = url;
            this.color = color;
        }

        @Override
        public void onClick(View widget) {
            if (widget == null) return;
            Context ctx = widget.getContext();
            if (ctx == null || !isSafeHttpUrl(url)) return;
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                if (!(ctx instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
            } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException e) {
                // 没有可用浏览器或链接被拦截时静默失败，不影响阅读。
            }
        }

        @Override
        public void updateDrawState(TextPaint ds) {
            ds.setColor(color);
            ds.setUnderlineText(true);
        }
    }

    private static final class InlineBudget {
        int left;

        InlineBudget(int left) {
            this.left = left;
        }
    }

    private static final class InlineText {
        final CharSequence text;
        final boolean hasLink;

        InlineText(CharSequence text, boolean hasLink) {
            this.text = text;
            this.hasLink = hasLink;
        }
    }

    private static final class Fence {
        char ch;
        int len;
        String language;
    }

    private static final class ListMarker {
        boolean ordered;
        int number;
        String markerText;
        int indent;
        int contentIndent;
        String rest;
    }

    private static final class ListItem {
        boolean ordered;
        String markerText;
        int level;
        final StringBuilder text = new StringBuilder();
    }

    private static final class LinkParse {
        int labelStart;
        int labelEnd;
        String url;
        int end;
    }
}
