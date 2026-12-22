package com.j4k.leafhost;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Database row / cell editor (V0.6.0): a full-screen dialog over the
 * Database tab. Choose a table there, then browse its rows with search
 * and pagination (50 per page), tap a row to edit it with type-aware
 * fields, or insert / duplicate / delete rows. All SQL lives in
 * DbManager (parameterized, transactional, primary-key or rowid
 * identity). The first write of a session auto-backs-up data.db using
 * the existing rotation; writing while the bot runs asks first
 * (stop the bot, or proceed with a warning). leafhost_meta and
 * internal SQLite tables open read-only.
 */
public final class RowEditor {
    private final Activity activity;
    private final BotStore.Bot bot;
    private final String table;
    private final Runnable onChanged;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Dialog dialog;
    private DbManager.TableSchema schema;
    private DbManager.RowPage pageData;
    private int page = 0;
    private String search = "";
    private boolean backupDone = false;
    private boolean proceedWarned = false;
    private boolean busy = false;

    private TextView bannerView;
    private TextView statusView;
    private TextView pageLabel;
    private LinearLayout listCol;
    private Button prevBtn;
    private Button nextBtn;
    private Button insertBtn;
    private EditText searchBox;

    private RowEditor(Activity activity, BotStore.Bot bot, String table,
                      Runnable onChanged) {
        this.activity = activity;
        this.bot = bot;
        this.table = table;
        this.onChanged = onChanged;
    }

    /** Open the row editor for one table of the bot's data.db. */
    public static void show(Activity activity, BotStore.Bot bot,
                            String table, Runnable onChanged) {
        new RowEditor(activity, bot, table, onChanged).open();
    }

    // ------------------------------------------------------------------ UI

    private void open() {
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout root = column();
        root.setBackgroundColor(Ui.bg(activity));
        root.setPadding(dp(14), dp(14), dp(14), dp(14));

        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ghostBtn("‹ Back", v -> dialog.dismiss()));
        head.addView(spacer(10));
        LinearLayout titles = column();
        titles.addView(text(table, 17, Ui.text(activity), true));
        titles.addView(text(bot.name + " · data.db · row editor",
                12, Ui.muted(activity), false));
        head.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(head);

        bannerView = text("", 12, 0xFFFBBF24, false);
        root.addView(pad(bannerView, 0, 8, 0, 0));

        LinearLayout searchRow = row();
        searchRow.setPadding(0, dp(10), 0, 0);
        searchBox = new EditText(activity);
        searchBox.setHint("Search rows (text in any column)");
        searchBox.setSingleLine(true);
        searchBox.setTextSize(14);
        searchBox.setTextColor(Ui.text(activity));
        searchBox.setHintTextColor(Ui.muted(activity));
        searchBox.setBackground(Ui.round(activity, Ui.card(activity), 14));
        searchBox.setPadding(dp(12), 0, dp(12), 0);
        searchBox.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchBox.setOnEditorActionListener((v, actionId, event) -> {
            applySearch();
            return true;
        });
        searchRow.addView(searchBox, new LinearLayout.LayoutParams(0,
                dp(44), 1));
        searchRow.addView(spacer(8));
        searchRow.addView(primaryBtn("Search", v -> applySearch()));
        root.addView(searchRow);

        LinearLayout actions = row();
        actions.setPadding(0, dp(8), 0, 0);
        insertBtn = primaryBtn("Insert row", v -> {
            if (schema != null && !schema.readOnly) {
                openRowForm(null, false);
            }
        });
        actions.addView(insertBtn, weightLp());
        actions.addView(spacer(8));
        actions.addView(ghostBtn("Refresh", v -> loadPage()), weightLp());
        actions.addView(spacer(8));
        actions.addView(ghostBtn("Clear search", v -> {
            searchBox.setText("");
            search = "";
            page = 0;
            loadPage();
        }), weightLp());
        root.addView(actions);

        statusView = text("Loading rows…", 12, Ui.muted(activity), false);
        root.addView(pad(statusView, 0, 10, 0, 0));

        listCol = column();
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.addView(listCol);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout pager = row();
        pager.setGravity(Gravity.CENTER_VERTICAL);
        pager.setPadding(0, dp(10), 0, 0);
        prevBtn = ghostBtn("‹ Previous", v -> {
            if (page > 0) { page--; loadPage(); }
        });
        nextBtn = ghostBtn("Next ›", v -> {
            if (pageData != null && page < pageData.pageCount() - 1) {
                page++;
                loadPage();
            }
        });
        pageLabel = text("", 12, Ui.muted(activity), true);
        pageLabel.setGravity(Gravity.CENTER);
        pager.addView(prevBtn, weightLp());
        pager.addView(pageLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        pager.addView(nextBtn, weightLp());
        root.addView(pager);

        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            window.setBackgroundDrawable(
                    Ui.round(activity, Ui.bg(activity), 0));
        }
        dialog.show();
        loadPage();
    }

    private void applySearch() {
        search = searchBox.getText().toString().trim();
        page = 0;
        loadPage();
    }

    private boolean botActive() {
        return BotEngine.isRunning(bot.id)
                || BotEngine.isStarting(bot.id)
                || BotEngine.isRestarting(bot.id);
    }

    // ------------------------------------------------------------- loading

    private void loadPage() {
        if (busy) return;
        busy = true;
        statusView.setText("Loading rows…");
        final int wantedPage = page;
        final String wantedSearch = search;
        new Thread(() -> {
            try {
                DbManager.RowPage result = DbManager.rowPage(bot, table,
                        wantedSearch, wantedPage, DbManager.ROW_PAGE_SIZE);
                handler.post(() -> {
                    busy = false;
                    if (!dialog.isShowing()) return;
                    pageData = result;
                    schema = result.schema;
                    page = result.page;
                    render();
                });
            } catch (Exception e) {
                handler.post(() -> {
                    busy = false;
                    if (!dialog.isShowing()) return;
                    statusView.setText("Rows could not be loaded.");
                    showError("Could not load rows", e.getMessage(),
                            null, null);
                });
            }
        }, "leafhost-row-editor").start();
    }

    private void render() {
        if (schema == null || pageData == null) return;
        StringBuilder banner = new StringBuilder();
        if (schema.readOnly) {
            banner.append(schema.readOnlyReason);
        } else {
            banner.append("Rows are identified by ")
                    .append(schema.identityLabel())
                    .append(". A backup of data.db is created "
                            + "automatically before the first edit.");
        }
        if (botActive()) {
            banner.append("\nThis bot is currently running. Editing "
                    + "while it writes can conflict; you will be asked "
                    + "to stop it first or proceed with a warning.");
        }
        bannerView.setText(banner.toString());
        bannerView.setTextColor(schema.readOnly || botActive()
                ? 0xFFFBBF24 : Ui.muted(activity));

        insertBtn.setEnabled(!schema.readOnly);
        insertBtn.setAlpha(schema.readOnly ? 0.45f : 1f);

        long from = pageData.total == 0 ? 0
                : (long) pageData.page * pageData.pageSize + 1;
        long to = Math.min(pageData.total,
                (long) (pageData.page + 1) * pageData.pageSize);
        statusView.setText(pageData.total == 0
                ? (search.isEmpty()
                        ? "This table has no rows yet."
                        : "No rows match \"" + search + "\".")
                : "Showing rows " + from + "–" + to + " of "
                        + pageData.total
                        + (search.isEmpty() ? ""
                                : " matching \"" + search + "\"")
                        + ". Tap a row to "
                        + (schema.readOnly ? "view it." : "edit it."));
        pageLabel.setText("Page " + (pageData.page + 1) + " of "
                + pageData.pageCount());
        prevBtn.setEnabled(pageData.page > 0);
        prevBtn.setAlpha(pageData.page > 0 ? 1f : 0.45f);
        boolean hasNext = pageData.page < pageData.pageCount() - 1;
        nextBtn.setEnabled(hasNext);
        nextBtn.setAlpha(hasNext ? 1f : 0.45f);

        listCol.removeAllViews();
        for (DbManager.Row row : pageData.rows) {
            listCol.addView(rowView(row));
        }
    }

    private View rowView(DbManager.Row row) {
        LinearLayout card = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        card.setLayoutParams(lp);
        LinearLayout top = row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(row.identityText(schema), 14,
                Ui.text(activity), true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        top.addView(text("›", 18, Ui.muted(activity), false));
        card.addView(top);
        StringBuilder sub = new StringBuilder();
        int shown = 0;
        for (DbManager.Column col : schema.columns) {
            if (col.pkIndex > 0 && schema.pkColumns().size() == 1) continue;
            if (shown >= 4) break;
            if (shown > 0) sub.append("  ·  ");
            sub.append(col.name).append('=')
                    .append(row.cell(schema, col.name).display(36));
            shown++;
        }
        if (sub.length() > 0) {
            TextView subView = text(sub.toString(), 12,
                    Ui.muted(activity), false);
            subView.setMaxLines(2);
            subView.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(pad(subView, 0, 4, 0, 0));
        }
        card.setOnClickListener(v -> openRowForm(row, false));
        card.setOnLongClickListener(v -> {
            rowActions(row);
            return true;
        });
        return card;
    }

    private void rowActions(DbManager.Row row) {
        if (schema.readOnly) {
            openRowForm(row, false);
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle(row.identityText(schema))
                .setItems(new String[]{"Edit row", "Duplicate row",
                        "Delete row"}, (d, which) -> {
                    if (which == 0) openRowForm(row, false);
                    else if (which == 1) duplicate(row);
                    else confirmDelete(row);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // -------------------------------------------------------------- writes

    private interface WriteTask {
        /** Runs off the UI thread; returns the success message. */
        String run() throws Exception;
    }

    /**
     * Gate every write: read-only tables are refused, a running bot
     * asks first (stop it, or proceed with a warning), and the first
     * write of the session auto-backs-up data.db before touching rows.
     */
    private void gateWrite(String action, WriteTask task,
                           String errorActionLabel, Runnable errorAction) {
        if (busy) {
            toast("Please wait for the current operation to finish.");
            return;
        }
        if (schema != null && schema.readOnly) {
            showError("Read-only table", schema.readOnlyReason, null, null);
            return;
        }
        if (botActive() && !proceedWarned) {
            new AlertDialog.Builder(activity)
                    .setTitle("Bot is running")
                    .setMessage("This bot is currently running and may "
                            + "write to data.db while you edit. Stopping "
                            + "it first is the safe option. You may also "
                            + "proceed with a warning; a backup of data.db "
                            + "is created automatically before the first "
                            + "edit either way.")
                    .setPositiveButton("Stop Bot and Continue", (d, w) -> {
                        BotEngine.stop(activity, bot);
                        toast("Bot stop requested.");
                        handler.postDelayed(
                                () -> executeWrite(action, task,
                                        errorActionLabel, errorAction),
                                1200);
                    })
                    .setNeutralButton("Proceed with Warning", (d, w) -> {
                        proceedWarned = true;
                        executeWrite(action, task,
                                errorActionLabel, errorAction);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        executeWrite(action, task, errorActionLabel, errorAction);
    }

    private void executeWrite(String action, WriteTask task,
                              String errorActionLabel,
                              Runnable errorAction) {
        busy = true;
        statusView.setText("Working…");
        new Thread(() -> {
            try {
                String backupNote = "";
                if (!backupDone) {
                    File backup = DbManager.beginRowEditSession(bot);
                    backupDone = true;
                    if (backup != null) {
                        backupNote = " Backup created: "
                                + backup.getName() + ".";
                        ActivityLog.record(activity,
                                "database_row_edit_backup", bot.id,
                                backup.getName());
                        LogStore.add(bot.id, "DB",
                                "Auto-backup created before row editing: "
                                        + backup.getName() + ".");
                    }
                }
                String message = task.run() + backupNote;
                handler.post(() -> {
                    busy = false;
                    toast(message);
                    if (onChanged != null) onChanged.run();
                    if (dialog.isShowing()) loadPage();
                });
            } catch (Exception e) {
                handler.post(() -> {
                    busy = false;
                    if (dialog.isShowing()) {
                        statusView.setText("The operation did not "
                                + "complete. No changes were saved.");
                    }
                    showError("Could not " + action, e.getMessage(),
                            errorActionLabel, errorAction);
                });
            }
        }, "leafhost-row-editor-write").start();
    }

    private void recordWrite(String type, String logMessage) {
        ActivityLog.record(activity, type, bot.id, table);
        LogStore.add(bot.id, "DB", logMessage);
    }

    private void confirmDelete(DbManager.Row row) {
        new AlertDialog.Builder(activity)
                .setTitle("Delete row?")
                .setMessage("Row " + row.identityText(schema)
                        + " in table \"" + table + "\" will be deleted "
                        + "permanently. A backup of data.db is created "
                        + "automatically before the first edit of this "
                        + "session and can be restored from Auto-backups "
                        + "on the Database tab.")
                .setPositiveButton("Delete", (d, w) ->
                        gateWrite("delete the row", () -> {
                            DbManager.deleteRow(bot, table, row);
                            recordWrite("database_row_deleted",
                                    "Row deleted from table " + table + ".");
                            return "Row deleted.";
                        }, null, null))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void duplicate(DbManager.Row row) {
        gateWrite("duplicate the row", () -> {
            DbManager.duplicateRow(bot, table, row);
            recordWrite("database_row_duplicated",
                    "Row duplicated in table " + table + ".");
            return "Row duplicated.";
        }, "Edit Copy Instead", () -> openRowForm(row, true));
    }

    // ------------------------------------------------------------ row form

    private static final class Field {
        DbManager.Column column;
        EditText edit;
        CheckBox nullBox;
    }

    /**
     * Edit form for an existing row (row != null), an insert form
     * (row == null), or an editable copy of a row (copy == true).
     * Read-only tables get a view-only form with no save button.
     */
    private void openRowForm(DbManager.Row row, boolean copy) {
        if (schema == null) return;
        boolean insert = row == null || copy;
        boolean viewOnly = schema.readOnly;
        List<Field> fields = new ArrayList<>();
        LinearLayout form = column();
        form.setPadding(dp(18), dp(6), dp(18), dp(6));
        if (copy) {
            form.addView(pad(text("Editable copy of "
                            + row.identityText(schema)
                            + ". Change any primary-key or unique values, "
                            + "then insert. Binary (BLOB) values are not "
                            + "copied in this form.",
                    12, Ui.muted(activity), false), 0, 0, 0, 8));
        } else if (insert) {
            form.addView(pad(text("Leave a non-text field empty to use "
                            + "its default value. Tick NULL to store "
                            + "NULL where the column allows it.",
                    12, Ui.muted(activity), false), 0, 0, 0, 8));
        }
        DbManager.Column intPk = schema.singleIntegerPk();
        for (DbManager.Column col : schema.columns) {
            DbManager.Cell cell = row == null
                    ? DbManager.Cell.nullCell()
                    : row.cell(schema, col.name);
            form.addView(pad(text(col.label(), 12,
                    Ui.accent(), true), 0, 10, 0, 4));
            Field field = new Field();
            field.column = col;
            fields.add(field);
            if (col.generated || col.isBlob() && !col.type.isEmpty()
                    || cell.kind == DbManager.Cell.BLOB) {
                String shown = cell.kind == DbManager.Cell.BLOB
                        ? "BLOB · " + BotStore.humanSize(cell.blobSize)
                                + "\n" + cell.hexPreview(32)
                        : row == null
                                ? "Not set (binary values cannot be "
                                        + "entered here)"
                                : cell.display(0);
                TextView value = text(shown, 13, Ui.text(activity), false);
                value.setTypeface(Typeface.MONOSPACE);
                form.addView(value);
                form.addView(text(col.generated
                                ? "Generated by SQLite; read-only."
                                : "Binary data is read-only here and "
                                        + "stays unchanged.",
                        11, Ui.muted(activity), false));
                continue;
            }
            EditText edit = new EditText(activity);
            edit.setTextSize(14);
            edit.setTextColor(Ui.text(activity));
            edit.setHintTextColor(Ui.muted(activity));
            edit.setBackground(Ui.round(activity, Ui.card(activity), 12));
            edit.setPadding(dp(12), dp(8), dp(12), dp(8));
            String affinity = col.affinity();
            if ("INTEGER".equals(affinity)) {
                edit.setInputType(InputType.TYPE_CLASS_NUMBER
                        | InputType.TYPE_NUMBER_FLAG_SIGNED);
                edit.setHint(col.type.toUpperCase().contains("BOOL")
                        ? "true or false" : "Whole number");
            } else if ("REAL".equals(affinity)) {
                edit.setInputType(InputType.TYPE_CLASS_NUMBER
                        | InputType.TYPE_NUMBER_FLAG_SIGNED
                        | InputType.TYPE_NUMBER_FLAG_DECIMAL);
                edit.setHint("Number");
            } else {
                edit.setInputType(InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
                edit.setMinLines(1);
                edit.setMaxLines(4);
                edit.setHint("NUMERIC".equals(affinity)
                        || col.type.isEmpty() ? "Number or text" : "Text");
            }
            boolean clearForCopy = copy && intPk != null
                    && col.name.equals(intPk.name);
            if (row != null && !clearForCopy && !cell.isNull()) {
                edit.setText(cell.editText());
            }
            edit.setEnabled(!viewOnly);
            field.edit = edit;
            form.addView(edit);
            if (col.defaultValue != null) {
                form.addView(text("Default: " + col.defaultValue,
                        11, Ui.muted(activity), false));
            }
            CheckBox nullBox = new CheckBox(activity);
            nullBox.setText("NULL");
            nullBox.setTextSize(13);
            nullBox.setTextColor(Ui.text(activity));
            boolean nullAllowed = !col.notNull && col.pkIndex == 0;
            nullBox.setEnabled(nullAllowed && !viewOnly);
            nullBox.setChecked(row != null && !clearForCopy
                    && cell.isNull());
            if (nullBox.isChecked()) edit.setEnabled(false);
            nullBox.setOnCheckedChangeListener((btn, checked) ->
                    edit.setEnabled(!checked && !viewOnly));
            field.nullBox = nullBox;
            form.addView(nullBox);
        }

        final AlertDialog[] formDialog = new AlertDialog[1];
        if (!insert && !viewOnly) {
            LinearLayout extra = row();
            extra.setPadding(0, dp(14), 0, 0);
            extra.addView(ghostBtn("Duplicate row", v -> {
                if (formDialog[0] != null) formDialog[0].dismiss();
                duplicate(row);
            }), weightLp());
            extra.addView(spacer(8));
            Button delete = ghostBtn("Delete row", v -> {
                if (formDialog[0] != null) formDialog[0].dismiss();
                confirmDelete(row);
            });
            delete.setTextColor(0xFFF87171);
            extra.addView(delete, weightLp());
            form.addView(extra);
        }

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(form);
        String title = viewOnly
                ? table + " · " + row.identityText(schema) + " (read-only)"
                : insert
                        ? (copy ? "Duplicate row in " + table
                                : "Insert row into " + table)
                        : "Edit row · " + row.identityText(schema);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(scroll)
                .setNegativeButton(viewOnly ? "Close" : "Cancel", null);
        if (!viewOnly) {
            // Placeholder: the real handler is attached after show()
            // so a validation error keeps the form (and input) open.
            builder.setPositiveButton(insert ? "Insert" : "Save", null);
        }
        AlertDialog dialog = builder.show();
        formDialog[0] = dialog;
        if (!viewOnly) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> {
                        Map<String, DbManager.Cell> values;
                        try {
                            values = collectValues(fields, insert);
                        } catch (Exception e) {
                            showError("Check the values", e.getMessage(),
                                    null, null);
                            return;
                        }
                        dialog.dismiss();
                        if (insert) {
                            gateWrite("insert the row", () -> {
                                long id = DbManager.insertRow(
                                        bot, table, values);
                                recordWrite("database_row_inserted",
                                        "Row inserted into table "
                                                + table + ".");
                                return id >= 0
                                        ? "Row inserted (rowid " + id + ")."
                                        : "Row inserted.";
                            }, null, null);
                        } else {
                            gateWrite("update the row", () -> {
                                DbManager.updateRow(bot, table, row, values);
                                recordWrite("database_row_updated",
                                        "Row updated in table " + table
                                                + ".");
                                return "Row updated.";
                            }, null, null);
                        }
                    });
        }
    }

    private Map<String, DbManager.Cell> collectValues(List<Field> fields,
                                                      boolean insert)
            throws Exception {
        Map<String, DbManager.Cell> values = new LinkedHashMap<>();
        for (Field field : fields) {
            if (field.edit == null) continue; // BLOB / generated: unchanged
            DbManager.Column col = field.column;
            boolean isNull = field.nullBox != null
                    && field.nullBox.isChecked();
            String text = field.edit.getText().toString();
            if (insert && !isNull && text.isEmpty()
                    && !"TEXT".equals(col.affinity())) {
                continue; // omit: DEFAULT / NULL / autoincrement applies
            }
            values.put(col.name, DbManager.parseCell(col, text, isNull));
        }
        return values;
    }

    // --------------------------------------------------------------- error

    private void showError(String title, String message,
                           String actionLabel, Runnable action) {
        String shown = message == null || message.isEmpty()
                ? "The operation failed for an unknown reason."
                : LogStore.mask(message);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(shown)
                .setPositiveButton("Copy error", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) activity
                            .getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText(
                                "LeafHost database error",
                                "LeafHost database error\nBot: " + bot.name
                                        + "\nTable: " + table
                                        + "\n" + shown));
                    }
                    toast("Error copied");
                })
                .setNegativeButton("Close", null);
        if (actionLabel != null && action != null) {
            builder.setNeutralButton(actionLabel, (d, w) -> action.run());
        }
        builder.show();
    }

    // ------------------------------------------------------------- helpers

    private int dp(float v) { return Ui.dp(activity, v); }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(activity);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(activity);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout card() {
        LinearLayout l = column();
        l.setBackground(Ui.cardBg(activity));
        l.setPadding(dp(12), dp(11), dp(12), dp(11));
        return l;
    }

    private Button baseBtn(String label, View.OnClickListener click) {
        Button b = new Button(activity);
        b.setText(label);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMaxLines(1);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setStateListAnimator(null);
        b.setOnClickListener(click);
        return b;
    }

    private Button primaryBtn(String label, View.OnClickListener click) {
        Button b = baseBtn(label, click);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Ui.onAccent());
        b.setBackground(Ui.round(activity, Ui.accent(), 14));
        return b;
    }

    private Button ghostBtn(String label, View.OnClickListener click) {
        Button b = baseBtn(label, click);
        b.setTextColor(Ui.text(activity));
        android.graphics.drawable.GradientDrawable g =
                Ui.round(activity, Ui.card(activity), 14);
        g.setStroke(Math.max(1, dp(1)), Ui.border(activity));
        b.setBackground(g);
        return b;
    }

    private LinearLayout.LayoutParams weightLp() {
        return new LinearLayout.LayoutParams(0, dp(44), 1);
    }

    private View spacer(int widthDp) {
        View v = new View(activity);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(widthDp), 1));
        return v;
    }

    private View pad(View v, int l, int t, int r, int b) {
        LinearLayout wrap = column();
        wrap.setPadding(dp(l), dp(t), dp(r), dp(b));
        wrap.addView(v);
        return wrap;
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
    }
}
