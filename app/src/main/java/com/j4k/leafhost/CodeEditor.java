package com.j4k.leafhost;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.UnderlineSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.chaquo.python.PyException;
import com.chaquo.python.Python;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native code editor (V0.6.0). No WebView: a monospace EditText with a
 * line-number gutter, lightweight tokenizer syntax highlighting
 * (Python / JavaScript / TypeScript / PHP / Go / Java / JSON / env),
 * search and replace, go to line, auto-indent, bracket auto-close and
 * matching, undo/redo, font size, word wrap, current-line and
 * error-line highlighting, and an unsaved indicator.
 *
 * Performance on the Samsung A05: highlighting is debounced and capped
 * (files over 200 KB stay plain and say so), undo snapshots are capped,
 * and bracket matching scans at most the highlighted range.
 *
 * Syntax check on save: Python uses the real embedded CPython
 * compile() (compile only, bot code is never executed by the check).
 * JavaScript/TypeScript and other languages get an honest basic check
 * (bracket, string and comment balance) because the Node supervisor
 * runs in a separate process with no synchronous check channel.
 */
public final class CodeEditor extends LinearLayout {

    public interface Listener {
        void onDirtyChanged(boolean dirty);
    }

    public static final int HIGHLIGHT_CAP = 200 * 1024;
    private static final int UNDO_CAP = 50;

    // Token types.
    public static final int T_KEYWORD = 1, T_STRING = 2, T_COMMENT = 3,
            T_NUMBER = 4, T_FUNCTION = 5, T_TYPE = 6, T_PROPERTY = 7,
            T_VARIABLE = 8, T_DECORATOR = 9;

    public static final class Token {
        public final int start, end, type;
        Token(int s, int e, int t) { start = s; end = e; type = t; }
    }

    public static final class SyntaxResult {
        public boolean ok = true;
        public int line = 0;
        public String message = "";
        /** "Python compile" / "basic check" / "JSON parse". */
        public String method = "basic check";
    }

    private final EditorEditText editor;
    private final TextView gutter;
    private final TextView status;
    private final LinearLayout findBar;
    private final EditText findInput;
    private final EditText replaceInput;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String language;
    private Listener listener;
    private boolean dirty;
    private boolean applying; // our own programmatic edit in progress
    private int fontSp;
    private boolean wrap;
    private int errorLine;
    private BackgroundColorSpan currentLineSpan;
    private BackgroundColorSpan errorSpan;
    private UnderlineSpan errorUnderline;
    private final List<BackgroundColorSpan> bracketSpans = new ArrayList<>();
    private final List<String> undoStack = new ArrayList<>();
    private final List<String> redoStack = new ArrayList<>();
    private String lastSnapshot = "";
    private long lastSnapshotAt;
    private int changeStart, changeBefore, changeCount;
    private int lastGutterLines = -1;
    private Runnable pendingHighlight;

    public CodeEditor(Context context, String language, String initialText) {
        super(context);
        setOrientation(VERTICAL);
        this.language = language == null ? "text" : language;
        fontSp = Ui.prefs(context).getInt("editor_font_sp", 13);
        if (fontSp < 10) fontSp = 10;
        if (fontSp > 20) fontSp = 20;
        wrap = Ui.prefs(context).getBoolean("editor_wrap", false);

        // ---- toolbar -------------------------------------------------
        LinearLayout toolbar = new LinearLayout(context);
        toolbar.setOrientation(HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.addView(toolBtn("Undo", v -> undo()));
        toolbar.addView(toolBtn("Redo", v -> redo()));
        toolbar.addView(toolBtn("Find", v -> toggleFind()));
        toolbar.addView(toolBtn("Line", v -> goToLineDialog()));
        toolbar.addView(toolBtn("Tab", v -> insertAtCursor("    ")));
        toolbar.addView(toolBtn(wrap ? "Wrap on" : "Wrap", v -> {
            wrap = !wrap;
            Ui.prefs(getContext()).edit().putBoolean("editor_wrap", wrap).apply();
            applyWrap();
            ((Button) v).setText(wrap ? "Wrap on" : "Wrap");
            updateStatus();
        }));
        toolbar.addView(toolBtn("A-", v -> setFontSp(fontSp - 1)));
        toolbar.addView(toolBtn("A+", v -> setFontSp(fontSp + 1)));
        HorizontalScrollView toolbarScroll = new HorizontalScrollView(context);
        toolbarScroll.setHorizontalScrollBarEnabled(false);
        toolbarScroll.addView(toolbar);
        addView(toolbarScroll, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));

        // ---- find / replace bar (hidden until Find) ------------------
        findBar = new LinearLayout(context);
        findBar.setOrientation(VERTICAL);
        findBar.setVisibility(GONE);
        LinearLayout findRow = new LinearLayout(context);
        findRow.setOrientation(HORIZONTAL);
        findRow.setGravity(Gravity.CENTER_VERTICAL);
        findInput = smallInput("Find");
        findRow.addView(findInput, new LayoutParams(0, dp(38), 1));
        findRow.addView(toolBtn("Prev", v -> findNext(false)));
        findRow.addView(toolBtn("Next", v -> findNext(true)));
        findRow.addView(toolBtn("✕", v -> findBar.setVisibility(GONE)));
        findBar.addView(findRow);
        LinearLayout replaceRow = new LinearLayout(context);
        replaceRow.setOrientation(HORIZONTAL);
        replaceRow.setGravity(Gravity.CENTER_VERTICAL);
        replaceInput = smallInput("Replace with");
        replaceRow.addView(replaceInput, new LayoutParams(0, dp(38), 1));
        replaceRow.addView(toolBtn("Replace", v -> replaceOne()));
        replaceRow.addView(toolBtn("All", v -> replaceAll()));
        findBar.addView(replaceRow);
        addView(findBar);

        status = new TextView(context);
        status.setTextSize(11);
        status.setTextColor(Ui.muted(context));
        status.setPadding(dp(2), dp(4), dp(2), dp(4));
        addView(status);

        // ---- gutter + editor -----------------------------------------
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(HORIZONTAL);
        body.setBackground(Ui.round(context,
                Ui.dark(context) ? 0xFF050A08 : 0xFFFFFFFF, 14));

        gutter = new TextView(context);
        gutter.setTypeface(Typeface.MONOSPACE);
        gutter.setTextColor(Ui.muted(context));
        gutter.setGravity(Gravity.TOP | Gravity.END);
        gutter.setIncludeFontPadding(false);
        gutter.setPadding(dp(8), dp(12), dp(8), dp(12));
        ScrollView gutterScroll = new ScrollView(context);
        gutterScroll.setVerticalScrollBarEnabled(false);
        gutterScroll.addView(gutter);
        body.addView(gutterScroll, new LayoutParams(dp(48),
                ViewGroup.LayoutParams.MATCH_PARENT));

        editor = new EditorEditText(context);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setTextColor(Ui.dark(context) ? 0xFFE5E7EB : 0xFF12211A);
        editor.setBackgroundColor(0x00000000);
        editor.setPadding(dp(8), dp(12), dp(12), dp(12));
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setIncludeFontPadding(false);
        editor.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setOnScrollSync((x, y) -> gutterScroll.scrollTo(0, y));
        editor.setOnSelectionSync(this::onCursorMoved);
        body.addView(editor, new LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1));
        addView(body, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        applyFont();
        applyWrap();
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start,
                                                    int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start,
                                                int before, int count) {
                changeStart = start;
                changeBefore = before;
                changeCount = count;
            }
            @Override public void afterTextChanged(Editable s) {
                if (applying) return;
                maybeSnapshot();
                autoEdit(s);
                setDirty(true);
                refreshGutter();
                scheduleHighlight();
                updateStatus();
            }
        });
        setText(initialText == null ? "" : initialText, true);
    }

    // ---- public API ----------------------------------------------------

    public void setListener(Listener l) { listener = l; }

    public String getText() { return editor.getText().toString(); }

    public boolean isDirty() { return dirty; }

    public void setLanguage(String language) {
        this.language = language == null ? "text" : language;
        scheduleHighlight();
        updateStatus();
    }

    public void setText(String text, boolean markClean) {
        applying = true;
        editor.setText(text == null ? "" : text);
        applying = false;
        undoStack.clear();
        redoStack.clear();
        lastSnapshot = getText();
        errorLine = 0;
        refreshGutter();
        highlightNow();
        if (markClean) setDirty(false);
        updateStatus();
    }

    public void markClean() {
        lastSnapshot = getText();
        setDirty(false);
        updateStatus();
    }

    /** Move the cursor to a 1-based line and scroll it into view. */
    public void goToLine(int line) {
        if (line < 1) line = 1;
        String text = getText();
        int pos = 0;
        int current = 1;
        while (current < line && pos < text.length()) {
            int nl = text.indexOf('\n', pos);
            if (nl < 0) { pos = text.length(); break; }
            pos = nl + 1;
            current++;
        }
        editor.requestFocus();
        editor.setSelection(Math.min(pos, text.length()));
        scrollToCursor();
        onCursorMoved();
    }

    /** Underline + tint an error line (0 clears it). */
    public void setErrorLine(int line) {
        errorLine = line;
        applyLineSpans();
        if (line > 0) goToLine(line);
    }

    public int cursorLine() {
        String text = getText();
        int sel = Math.min(editor.getSelectionStart(), text.length());
        int line = 1;
        for (int i = 0; i < sel; i++) if (text.charAt(i) == '\n') line++;
        return line;
    }

    // ---- toolbar helpers ------------------------------------------------

    private int dp(float v) { return Ui.dp(getContext(), v); }

    private Button toolBtn(String label, OnClickListener click) {
        Button b = new Button(getContext());
        b.setText(label);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(32));
        b.setMinimumHeight(dp(32));
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setStateListAnimator(null);
        b.setTextColor(Ui.text(getContext()));
        android.graphics.drawable.GradientDrawable g =
                Ui.round(getContext(), Ui.card(getContext()), 10);
        g.setStroke(Math.max(1, dp(1)), Ui.border(getContext()));
        b.setBackground(g);
        LayoutParams lp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        lp.rightMargin = dp(6);
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(2);
        b.setLayoutParams(lp);
        b.setOnClickListener(click);
        return b;
    }

    private EditText smallInput(String hint) {
        EditText e = new EditText(getContext());
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(13);
        e.setTextColor(Ui.text(getContext()));
        e.setHintTextColor(Ui.muted(getContext()));
        e.setBackground(Ui.cardBg(getContext()));
        e.setPadding(dp(10), 0, dp(10), 0);
        e.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        return e;
    }

    private void setFontSp(int sp) {
        fontSp = Math.max(10, Math.min(20, sp));
        Ui.prefs(getContext()).edit().putInt("editor_font_sp", fontSp).apply();
        applyFont();
        refreshGutter();
        updateStatus();
    }

    private void applyFont() {
        editor.setTextSize(fontSp);
        gutter.setTextSize(fontSp);
        editor.setLineSpacing(0, 1.15f);
        gutter.setLineSpacing(0, 1.15f);
    }

    private void applyWrap() {
        editor.setHorizontallyScrolling(!wrap);
    }

    private void setDirty(boolean value) {
        if (dirty == value) return;
        dirty = value;
        if (listener != null) listener.onDirtyChanged(dirty);
    }

    private void updateStatus() {
        String text = getText();
        int sel = Math.min(Math.max(0, editor.getSelectionStart()),
                text.length());
        int line = 1;
        int col = 1;
        for (int i = 0; i < sel; i++) {
            if (text.charAt(i) == '\n') { line++; col = 1; }
            else col++;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Ln ").append(line).append(", Col ").append(col);
        sb.append("  ·  ").append(languageLabel(language));
        sb.append(dirty ? "  ·  Unsaved" : "  ·  Saved");
        if (text.length() > HIGHLIGHT_CAP) {
            sb.append("  ·  Highlighting off (file over 200 KB)");
        }
        if (wrap) sb.append("  ·  Wrap on");
        status.setText(sb.toString());
    }

    public static String languageLabel(String lang) {
        if ("python".equals(lang)) return "Python";
        if ("javascript".equals(lang)) return "JavaScript";
        if ("typescript".equals(lang)) return "TypeScript";
        if ("php".equals(lang)) return "PHP";
        if ("go".equals(lang)) return "Go";
        if ("java".equals(lang)) return "Java";
        if ("json".equals(lang)) return "JSON";
        if ("env".equals(lang)) return "Env";
        return "Text";
    }

    /** Editor language for a file name (finer than BotStore's). */
    public static String languageForFileName(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        if (n.endsWith(".py")) return "python";
        if (n.endsWith(".ts")) return "typescript";
        if (n.endsWith(".js") || n.endsWith(".mjs") || n.endsWith(".cjs")) {
            return "javascript";
        }
        if (n.endsWith(".php")) return "php";
        if (n.endsWith(".go")) return "go";
        if (n.endsWith(".java")) return "java";
        if (n.endsWith(".json")) return "json";
        if (n.endsWith(".env") || n.equals(".env")
                || n.endsWith("env.properties")
                || n.endsWith(".properties")) return "env";
        return "text";
    }

    // ---- gutter / line spans ---------------------------------------------

    private void refreshGutter() {
        String text = getText();
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') lines++;
        }
        if (lines == lastGutterLines) return;
        lastGutterLines = lines;
        StringBuilder sb = new StringBuilder(lines * 4);
        for (int i = 1; i <= lines; i++) {
            if (i > 1) sb.append('\n');
            sb.append(i);
        }
        gutter.setText(sb.toString());
    }

    private int[] lineRange(String text, int line) {
        int start = 0;
        int current = 1;
        while (current < line) {
            int nl = text.indexOf('\n', start);
            if (nl < 0) return new int[]{text.length(), text.length()};
            start = nl + 1;
            current++;
        }
        int end = text.indexOf('\n', start);
        if (end < 0) end = text.length();
        return new int[]{start, end};
    }

    private void onCursorMoved() {
        applyLineSpans();
        updateStatus();
    }

    private void applyLineSpans() {
        Editable text = editor.getText();
        if (currentLineSpan != null) text.removeSpan(currentLineSpan);
        if (errorSpan != null) text.removeSpan(errorSpan);
        if (errorUnderline != null) text.removeSpan(errorUnderline);
        for (BackgroundColorSpan s : bracketSpans) text.removeSpan(s);
        bracketSpans.clear();
        boolean dark = Ui.dark(getContext());
        int[] cur = lineRange(text.toString(), cursorLine());
        if (cur[1] > cur[0]) {
            currentLineSpan = new BackgroundColorSpan(
                    dark ? 0xFF12241C : 0xFFE4F2E9);
            text.setSpan(currentLineSpan, cur[0], cur[1],
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (errorLine > 0) {
            int[] err = lineRange(text.toString(), errorLine);
            if (err[1] > err[0]) {
                errorSpan = new BackgroundColorSpan(
                        dark ? 0xFF3A1518 : 0xFFFDE8E8);
                errorUnderline = new UnderlineSpan();
                text.setSpan(errorSpan, err[0], err[1],
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                text.setSpan(errorUnderline, err[0], err[1],
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        highlightBrackets(text);
    }

    private void highlightBrackets(Editable text) {
        int sel = editor.getSelectionStart();
        int[] pair = bracketPair(text.toString(), sel);
        if (pair == null) return;
        boolean dark = Ui.dark(getContext());
        for (int pos : pair) {
            BackgroundColorSpan span = new BackgroundColorSpan(
                    dark ? 0xFF14532D : 0xFFBBF7D0);
            text.setSpan(span, pos, pos + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            bracketSpans.add(span);
        }
    }

    /** Matching bracket positions around the cursor, or null. */
    static int[] bracketPair(String text, int sel) {
        if (text == null || text.length() > HIGHLIGHT_CAP) return null;
        String opens = "([{";
        String closes = ")]}";
        int pos = -1;
        boolean forward = true;
        if (sel < text.length() && opens.indexOf(text.charAt(sel)) >= 0) {
            pos = sel; forward = true;
        } else if (sel > 0 && closes.indexOf(text.charAt(sel - 1)) >= 0) {
            pos = sel - 1; forward = false;
        } else if (sel < text.length()
                && closes.indexOf(text.charAt(sel)) >= 0) {
            pos = sel; forward = false;
        } else if (sel > 0 && opens.indexOf(text.charAt(sel - 1)) >= 0) {
            pos = sel - 1; forward = true;
        }
        if (pos < 0) return null;
        char at = text.charAt(pos);
        char want = forward ? closes.charAt(opens.indexOf(at))
                : opens.charAt(closes.indexOf(at));
        int depth = 0;
        if (forward) {
            for (int i = pos; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch == at) depth++;
                else if (ch == want && --depth == 0) return new int[]{pos, i};
            }
        } else {
            for (int i = pos; i >= 0; i--) {
                char ch = text.charAt(i);
                if (ch == at) depth++;
                else if (ch == want && --depth == 0) return new int[]{i, pos};
            }
        }
        return null;
    }

    private void scrollToCursor() {
        try {
            android.text.Layout layout = editor.getLayout();
            if (layout == null) return;
            int line = layout.getLineForOffset(
                    Math.min(editor.getSelectionStart(), getText().length()));
            int y = layout.getLineTop(line) - dp(60);
            editor.scrollTo(editor.getScrollX(), Math.max(0, y));
        } catch (Exception ignored) {}
    }

    // ---- editing behaviour ------------------------------------------------

    private void insertAtCursor(String s) {
        int start = Math.max(0, editor.getSelectionStart());
        int end = Math.max(start, editor.getSelectionEnd());
        editor.getText().replace(start, end, s);
        editor.setSelection(start + s.length());
    }

    private void maybeSnapshot() {
        long now = System.currentTimeMillis();
        String current = getText();
        if (current.equals(lastSnapshot)) return;
        if (now - lastSnapshotAt < 700 && changeCount <= 1
                && changeBefore <= 1) {
            return; // typing burst: one undo step for the burst
        }
        if (lastSnapshot.length() <= HIGHLIGHT_CAP) {
            undoStack.add(lastSnapshot);
            while (undoStack.size() > UNDO_CAP) undoStack.remove(0);
        }
        redoStack.clear();
        lastSnapshot = current;
        lastSnapshotAt = now;
    }

    private void undo() {
        if (undoStack.isEmpty()) return;
        redoStack.add(getText());
        String prev = undoStack.remove(undoStack.size() - 1);
        int sel = Math.min(editor.getSelectionStart(), prev.length());
        applying = true;
        editor.setText(prev);
        applying = false;
        lastSnapshot = prev;
        editor.setSelection(sel);
        setDirty(true);
        refreshGutter();
        highlightNow();
        updateStatus();
    }

    private void redo() {
        if (redoStack.isEmpty()) return;
        undoStack.add(getText());
        String next = redoStack.remove(redoStack.size() - 1);
        int sel = Math.min(editor.getSelectionStart(), next.length());
        applying = true;
        editor.setText(next);
        applying = false;
        lastSnapshot = next;
        editor.setSelection(sel);
        setDirty(true);
        refreshGutter();
        highlightNow();
        updateStatus();
    }

    /**
     * Auto-indent on newline and bracket/quote auto-close. Runs inside
     * afterTextChanged with the applying guard so our own insert does
     * not recurse.
     */
    private void autoEdit(Editable s) {
        if (changeCount != 1 || changeBefore != 0) return;
        int at = changeStart;
        if (at < 0 || at >= s.length()) return;
        char inserted = s.charAt(at);
        if (inserted == '\n') {
            // Indent of the line above, plus one level after : { ( [
            int lineStart = at;
            while (lineStart > 0 && s.charAt(lineStart - 1) != '\n') lineStart--;
            int i = lineStart;
            while (i < at && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
            String indent = s.subSequence(lineStart, i).toString();
            String prevLine = s.subSequence(lineStart, at).toString().trim();
            if (prevLine.endsWith(":") || prevLine.endsWith("{")
                    || prevLine.endsWith("(") || prevLine.endsWith("[")) {
                indent += "python".equals(language) ? "    " : "  ";
            }
            if (!indent.isEmpty()) {
                applying = true;
                s.insert(at + 1, indent);
                applying = false;
                editor.setSelection(at + 1 + indent.length());
            }
            return;
        }
        String opens = "([{";
        String closes = ")]}";
        int openIdx = opens.indexOf(inserted);
        if (openIdx >= 0) {
            char closer = closes.charAt(openIdx);
            char next = at + 1 < s.length() ? s.charAt(at + 1) : '\0';
            if (next != closer) {
                applying = true;
                s.insert(at + 1, String.valueOf(closer));
                applying = false;
                editor.setSelection(at + 1);
            }
            return;
        }
        if (closes.indexOf(inserted) >= 0) {
            // Typing a closer over the auto-closed one: step over it.
            char next = at + 1 < s.length() ? s.charAt(at + 1) : '\0';
            if (next == inserted) {
                applying = true;
                s.delete(at, at + 1);
                applying = false;
                editor.setSelection(at + 1);
            }
            return;
        }
        if (inserted == '"' || inserted == '\'' || inserted == '`') {
            char prev = at > 0 ? s.charAt(at - 1) : '\0';
            char next = at + 1 < s.length() ? s.charAt(at + 1) : '\0';
            boolean wordPrev = Character.isLetterOrDigit(prev)
                    || prev == '_';
            if (!wordPrev && next != inserted
                    && !Character.isLetterOrDigit(next)) {
                applying = true;
                s.insert(at + 1, String.valueOf(inserted));
                applying = false;
                editor.setSelection(at + 1);
            }
        }
    }

    // ---- find / replace / go to line ---------------------------------------

    private void toggleFind() {
        boolean show = findBar.getVisibility() != VISIBLE;
        findBar.setVisibility(show ? VISIBLE : GONE);
        if (show) findInput.requestFocus();
    }

    private void findNext(boolean forward) {
        String query = findInput.getText().toString();
        if (query.isEmpty()) return;
        String text = getText();
        int from = forward ? editor.getSelectionEnd()
                : Math.max(0, editor.getSelectionStart() - 1);
        int idx = forward ? text.indexOf(query, from)
                : text.lastIndexOf(query, from);
        if (idx < 0) {
            idx = forward ? text.indexOf(query)
                    : text.lastIndexOf(query);
        }
        if (idx < 0) {
            status.setText("Not found: " + query);
            return;
        }
        editor.requestFocus();
        editor.setSelection(idx, idx + query.length());
        scrollToCursor();
        updateStatus();
    }

    private void replaceOne() {
        String query = findInput.getText().toString();
        if (query.isEmpty()) return;
        String selected = getText().substring(
                Math.min(editor.getSelectionStart(), getText().length()),
                Math.min(editor.getSelectionEnd(), getText().length()));
        if (query.equals(selected)) {
            insertAtCursor(replaceInput.getText().toString());
        }
        findNext(true);
    }

    private void replaceAll() {
        String query = findInput.getText().toString();
        if (query.isEmpty()) return;
        String text = getText();
        String replacement = replaceInput.getText().toString();
        int count = 0;
        int idx = 0;
        StringBuilder sb = new StringBuilder();
        while (true) {
            int found = text.indexOf(query, idx);
            if (found < 0) break;
            sb.append(text, idx, found).append(replacement);
            idx = found + query.length();
            count++;
        }
        if (count == 0) {
            status.setText("Not found: " + query);
            return;
        }
        sb.append(text.substring(idx));
        applying = true;
        editor.setText(sb.toString());
        applying = false;
        setDirty(true);
        refreshGutter();
        highlightNow();
        status.setText("Replaced " + count + " occurrence(s). Unsaved.");
    }

    private void goToLineDialog() {
        EditText input = smallInput("Line number");
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout wrapView = new LinearLayout(getContext());
        wrapView.setOrientation(VERTICAL);
        wrapView.setPadding(dp(20), dp(8), dp(20), 0);
        wrapView.addView(input, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        new AlertDialog.Builder(getContext())
                .setTitle("Go to line")
                .setView(wrapView)
                .setPositiveButton("Go", (d, w) -> {
                    try {
                        goToLine(Integer.parseInt(
                                input.getText().toString().trim()));
                    } catch (Exception ignored) {}
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---- highlighting -------------------------------------------------------

    private void scheduleHighlight() {
        if (pendingHighlight != null) {
            handler.removeCallbacks(pendingHighlight);
        }
        pendingHighlight = this::highlightNow;
        handler.postDelayed(pendingHighlight, 350);
    }

    private void highlightNow() {
        Editable text = editor.getText();
        for (ForegroundColorSpan span : text.getSpans(0, text.length(),
                ForegroundColorSpan.class)) {
            text.removeSpan(span);
        }
        String code = text.toString();
        if (code.length() > HIGHLIGHT_CAP || "text".equals(language)) {
            applyLineSpans();
            return;
        }
        boolean dark = Ui.dark(getContext());
        for (Token t : tokenize(code, language)) {
            if (t.end > t.start && t.end <= code.length()) {
                text.setSpan(new ForegroundColorSpan(
                        tokenColor(t.type, dark)), t.start, t.end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        applyLineSpans();
    }

    static int tokenColor(int type, boolean dark) {
        switch (type) {
            case T_KEYWORD: return dark ? 0xFFC084FC : 0xFF7C3AED;
            case T_STRING: return dark ? 0xFFFBBF24 : 0xFFB45309;
            case T_COMMENT: return dark ? 0xFF6B7C72 : 0xFF7A8A80;
            case T_NUMBER: return dark ? 0xFFF472B6 : 0xFFDB2777;
            case T_FUNCTION: return dark ? 0xFF60A5FA : 0xFF2563EB;
            case T_TYPE: return dark ? 0xFF2DD4BF : 0xFF0F766E;
            case T_PROPERTY: return dark ? 0xFF93C5FD : 0xFF1D4ED8;
            case T_VARIABLE: return dark ? 0xFFFCA5A5 : 0xFFB91C1C;
            case T_DECORATOR: return dark ? 0xFFFACC15 : 0xFFA16207;
            default: return dark ? 0xFFE5E7EB : 0xFF12211A;
        }
    }

    // ---- tokenizer (pure; mirror-tested) ------------------------------------

    static final String KW_PYTHON = "and as assert async await break class continue def del elif else except finally for from global if import in is lambda nonlocal not or pass raise return try while with yield True False None print len range str int float bool list dict set tuple";
    static final String KW_JAVASCRIPT = "async await break case catch class const continue debugger default delete do else export extends finally for from function if import in instanceof let new of return static super switch this throw try typeof var void while yield true false null undefined console require module exports process";
    static final String KW_TYPESCRIPT = "async await break case catch class const continue default delete do else enum export extends finally for from function if implements import in instanceof interface let namespace new of private protected public readonly return static super switch this throw try type typeof var void while yield true false null undefined string number boolean any unknown never console require";
    static final String KW_PHP = "abstract as break case catch class const continue declare default do echo else elseif enddeclare endfor endforeach endif endswitch endwhile extends final finally fn for foreach function global goto if implements include include_once instanceof insteadof interface namespace new private protected public require require_once return static switch throw trait try use var while yield true false null print";
    static final String KW_GO = "break case chan const continue default defer else fallthrough for func go goto if import interface map package range return select struct switch type var true false nil iota string int int64 float64 bool byte error fmt";
    static final String KW_JAVA = "abstract assert boolean break byte case catch char class const continue default do double else enum extends final finally float for goto if implements import instanceof int interface long native new package private protected public return short static strictfp super switch synchronized this throw throws transient try void volatile while true false null var record sealed permits String System";

    private static Set<String> keywords(String language) {
        String words;
        if ("python".equals(language)) words = KW_PYTHON;
        else if ("javascript".equals(language)) words = KW_JAVASCRIPT;
        else if ("typescript".equals(language)) words = KW_TYPESCRIPT;
        else if ("php".equals(language)) words = KW_PHP;
        else if ("go".equals(language)) words = KW_GO;
        else if ("java".equals(language)) words = KW_JAVA;
        else words = "";
        Set<String> set = new HashSet<>();
        for (String w : words.split(" ")) if (!w.isEmpty()) set.add(w);
        return set;
    }

    /**
     * Lightweight scanner: comments, strings (including Python triple
     * quotes and JS template literals), numbers, keywords, function
     * calls, types, properties, PHP $variables, decorators, JSON keys
     * and env keys. Not a parser; it never throws on broken code.
     */
    public static List<Token> tokenize(String code, String language) {
        List<Token> out = new ArrayList<>();
        if (code == null || code.isEmpty()) return out;
        String lang = language == null ? "text" : language;
        Set<String> kw = keywords(lang);
        boolean hashComment = "python".equals(lang) || "php".equals(lang)
                || "env".equals(lang);
        boolean slashComment = !"python".equals(lang) && !"env".equals(lang)
                && !"json".equals(lang);
        int n = code.length();
        int i = 0;
        boolean lineStart = true;
        while (i < n && out.size() < 20000) {
            char ch = code.charAt(i);
            if (ch == '\n') { lineStart = true; i++; continue; }
            if (ch == ' ' || ch == '\t' || ch == '\r') { i++; continue; }

            // env: KEY=value, key coloured, rest of line plain/string.
            if ("env".equals(lang) && lineStart && ch != '#') {
                int eq = code.indexOf('=', i);
                int nl = code.indexOf('\n', i);
                if (eq > i && (nl < 0 || eq < nl)) {
                    out.add(new Token(i, eq, T_PROPERTY));
                    i = eq + 1;
                    lineStart = false;
                    continue;
                }
            }
            lineStart = false;

            // Comments.
            if (hashComment && ch == '#') {
                int end = code.indexOf('\n', i);
                if (end < 0) end = n;
                out.add(new Token(i, end, T_COMMENT));
                i = end;
                continue;
            }
            if (slashComment && ch == '/' && i + 1 < n
                    && code.charAt(i + 1) == '/') {
                int end = code.indexOf('\n', i);
                if (end < 0) end = n;
                out.add(new Token(i, end, T_COMMENT));
                i = end;
                continue;
            }
            if (slashComment && ch == '/' && i + 1 < n
                    && code.charAt(i + 1) == '*') {
                int end = code.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                out.add(new Token(i, end, T_COMMENT));
                i = end;
                continue;
            }

            // Python triple-quoted strings.
            if ("python".equals(lang) && (ch == '"' || ch == '\'')
                    && i + 2 < n && code.charAt(i + 1) == ch
                    && code.charAt(i + 2) == ch) {
                String close = "" + ch + ch + ch;
                int end = code.indexOf(close, i + 3);
                end = end < 0 ? n : end + 3;
                out.add(new Token(i, end, T_STRING));
                i = end;
                continue;
            }

            // Strings.
            if (ch == '"' || ch == '\''
                    || (ch == '`' && ("javascript".equals(lang)
                    || "typescript".equals(lang) || "go".equals(lang)))) {
                int j = i + 1;
                while (j < n) {
                    char c = code.charAt(j);
                    if (c == '\\' && ch != '`') { j += 2; continue; }
                    if (c == ch) { j++; break; }
                    if (c == '\n' && ch != '`') break;
                    j++;
                }
                int type = T_STRING;
                if ("json".equals(lang)) {
                    int k = j;
                    while (k < n && (code.charAt(k) == ' '
                            || code.charAt(k) == '\t')) k++;
                    if (k < n && code.charAt(k) == ':') type = T_PROPERTY;
                }
                out.add(new Token(i, Math.min(j, n), type));
                i = j;
                continue;
            }

            // Decorators / annotations.
            if (ch == '@' && i + 1 < n
                    && (Character.isLetter(code.charAt(i + 1))
                    || code.charAt(i + 1) == '_')) {
                int j = i + 1;
                while (j < n && (Character.isLetterOrDigit(code.charAt(j))
                        || code.charAt(j) == '_' || code.charAt(j) == '.')) j++;
                out.add(new Token(i, j, T_DECORATOR));
                i = j;
                continue;
            }

            // PHP variables.
            if ("php".equals(lang) && ch == '$' && i + 1 < n
                    && (Character.isLetter(code.charAt(i + 1))
                    || code.charAt(i + 1) == '_')) {
                int j = i + 1;
                while (j < n && (Character.isLetterOrDigit(code.charAt(j))
                        || code.charAt(j) == '_')) j++;
                out.add(new Token(i, j, T_VARIABLE));
                i = j;
                continue;
            }

            // Numbers.
            if (Character.isDigit(ch)) {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(code.charAt(j))
                        || code.charAt(j) == '.' || code.charAt(j) == '_')) j++;
                out.add(new Token(i, j, T_NUMBER));
                i = j;
                continue;
            }

            // Identifiers / keywords.
            if (Character.isLetter(ch) || ch == '_' || ch == '$') {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(code.charAt(j))
                        || code.charAt(j) == '_' || code.charAt(j) == '$')) j++;
                String word = code.substring(i, j);
                int type = 0;
                if (kw.contains(word)
                        || ("json".equals(lang) && ("true".equals(word)
                        || "false".equals(word) || "null".equals(word)))) {
                    type = T_KEYWORD;
                } else {
                    int k = j;
                    while (k < n && (code.charAt(k) == ' '
                            || code.charAt(k) == '\t')) k++;
                    char prev = i > 0 ? code.charAt(i - 1) : '\0';
                    if (k < n && code.charAt(k) == '(') type = T_FUNCTION;
                    else if (prev == '.') type = T_PROPERTY;
                    else if (Character.isUpperCase(word.charAt(0))) {
                        type = T_TYPE;
                    }
                }
                if (type != 0) out.add(new Token(i, j, type));
                i = j;
                continue;
            }
            i++;
        }
        return out;
    }

    // ---- syntax check --------------------------------------------------------

    /**
     * Check syntax without running bot code. Python: real CPython
     * compile(). JSON: real parse. Others: basic bracket/string/comment
     * balance, labelled as such. Call off the UI thread for Python.
     */
    public static SyntaxResult checkSyntax(String code, String language,
                                           String fileName) {
        SyntaxResult r = new SyntaxResult();
        String text = code == null ? "" : code;
        if ("python".equals(language)) {
            r.method = "Python compile";
            if (text.length() > 512 * 1024) {
                r.method = "basic check (file too large for compile check)";
                return basicCheck(text, language, r);
            }
            try {
                if (!Python.isStarted()) {
                    r.method = "basic check (Python engine not started)";
                    return basicCheck(text, language, r);
                }
                Python.getInstance().getModule("builtins")
                        .callAttr("compile", text,
                                fileName == null ? "main.py" : fileName,
                                "exec");
                r.ok = true;
                return r;
            } catch (PyException e) {
                r.ok = false;
                String msg = String.valueOf(e.getMessage());
                r.message = msg;
                Matcher m = Pattern.compile("line\\s*(\\d+)").matcher(msg);
                if (m.find()) {
                    try { r.line = Integer.parseInt(m.group(1)); }
                    catch (Exception ignored) {}
                }
                return r;
            } catch (Throwable t) {
                r.method = "basic check (compile check unavailable)";
                return basicCheck(text, language, r);
            }
        }
        if ("json".equals(language)) {
            r.method = "JSON parse";
            String trimmed = text.trim();
            try {
                if (trimmed.startsWith("{")) {
                    new org.json.JSONObject(trimmed);
                } else if (trimmed.startsWith("[")) {
                    new org.json.JSONArray(trimmed);
                } else if (!trimmed.isEmpty()) {
                    throw new Exception("JSON must start with { or [");
                }
                r.ok = true;
            } catch (Exception e) {
                r.ok = false;
                r.message = String.valueOf(e.getMessage());
            }
            return r;
        }
        r.method = "basic check";
        return basicCheck(text, language, r);
    }

    /** Bracket / string / comment balance with line reporting. */
    static SyntaxResult basicCheck(String code, String language,
                                   SyntaxResult r) {
        String opens = "([{";
        String closes = ")]}";
        List<Character> stack = new ArrayList<>();
        List<Integer> lines = new ArrayList<>();
        int line = 1;
        int n = code.length();
        int i = 0;
        boolean hashComment = "python".equals(language)
                || "php".equals(language) || "env".equals(language);
        while (i < n) {
            char ch = code.charAt(i);
            if (ch == '\n') { line++; i++; continue; }
            if (hashComment && ch == '#') {
                while (i < n && code.charAt(i) != '\n') i++;
                continue;
            }
            if (ch == '/' && i + 1 < n && code.charAt(i + 1) == '/'
                    && !"python".equals(language)) {
                while (i < n && code.charAt(i) != '\n') i++;
                continue;
            }
            if (ch == '/' && i + 1 < n && code.charAt(i + 1) == '*'
                    && !"python".equals(language)) {
                int startLine = line;
                i += 2;
                boolean closed = false;
                while (i < n) {
                    if (code.charAt(i) == '\n') line++;
                    if (code.charAt(i) == '*' && i + 1 < n
                            && code.charAt(i + 1) == '/') {
                        i += 2;
                        closed = true;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    r.ok = false;
                    r.line = startLine;
                    r.message = "Unclosed /* comment starting at line "
                            + startLine;
                    return r;
                }
                continue;
            }
            if ("python".equals(language) && (ch == '"' || ch == '\'')
                    && i + 2 < n && code.charAt(i + 1) == ch
                    && code.charAt(i + 2) == ch) {
                String close = "" + ch + ch + ch;
                int end = code.indexOf(close, i + 3);
                if (end < 0) {
                    r.ok = false;
                    r.line = line;
                    r.message = "Unclosed triple-quoted string at line "
                            + line;
                    return r;
                }
                for (int k = i; k < end; k++) {
                    if (code.charAt(k) == '\n') line++;
                }
                i = end + 3;
                continue;
            }
            if (ch == '"' || ch == '\'' || ch == '`') {
                int startLine = line;
                i++;
                boolean closed = false;
                while (i < n) {
                    char c = code.charAt(i);
                    if (c == '\\') { i += 2; continue; }
                    if (c == ch) { i++; closed = true; break; }
                    if (c == '\n') {
                        if (ch != '`') break;
                        line++;
                    }
                    i++;
                }
                if (!closed) {
                    r.ok = false;
                    r.line = startLine;
                    r.message = "Unclosed string starting at line "
                            + startLine;
                    return r;
                }
                continue;
            }
            if (opens.indexOf(ch) >= 0) {
                stack.add(ch);
                lines.add(line);
            } else if (closes.indexOf(ch) >= 0) {
                if (stack.isEmpty()) {
                    r.ok = false;
                    r.line = line;
                    r.message = "Unmatched '" + ch + "' at line " + line;
                    return r;
                }
                char open = stack.remove(stack.size() - 1);
                lines.remove(lines.size() - 1);
                if (closes.indexOf(ch) != opens.indexOf(open)) {
                    r.ok = false;
                    r.line = line;
                    r.message = "Mismatched '" + open + "' and '" + ch
                            + "' at line " + line;
                    return r;
                }
            }
            i++;
        }
        if (!stack.isEmpty()) {
            r.ok = false;
            r.line = lines.get(lines.size() - 1);
            r.message = "Unclosed '" + stack.get(stack.size() - 1)
                    + "' opened at line " + r.line;
            return r;
        }
        // Python: mixed tabs/spaces indentation is a common crash.
        if ("python".equals(language)) {
            String[] split = code.split("\n", -1);
            for (int ln = 0; ln < split.length; ln++) {
                String s = split[ln];
                int j = 0;
                boolean tab = false;
                boolean space = false;
                while (j < s.length()
                        && (s.charAt(j) == ' ' || s.charAt(j) == '\t')) {
                    if (s.charAt(j) == '\t') tab = true;
                    else space = true;
                    j++;
                }
                if (tab && space) {
                    r.ok = false;
                    r.line = ln + 1;
                    r.message = "Mixed tabs and spaces in indentation at "
                            + "line " + (ln + 1);
                    return r;
                }
            }
        }
        r.ok = true;
        return r;
    }

    /** EditText with scroll/selection callbacks for gutter sync. */
    private static final class EditorEditText extends EditText {
        interface ScrollSync { void onScroll(int x, int y); }
        private ScrollSync scrollSync;
        private Runnable selectionSync;

        EditorEditText(Context context) { super(context); }

        void setOnScrollSync(ScrollSync s) { scrollSync = s; }
        void setOnSelectionSync(Runnable r) { selectionSync = r; }

        @Override protected void onScrollChanged(int horiz, int vert,
                                                 int oldHoriz, int oldVert) {
            super.onScrollChanged(horiz, vert, oldHoriz, oldVert);
            if (scrollSync != null) scrollSync.onScroll(horiz, vert);
        }

        @Override protected void onSelectionChanged(int selStart, int selEnd) {
            super.onSelectionChanged(selStart, selEnd);
            if (selectionSync != null) selectionSync.run();
        }
    }
}
