package opensuite.dominvader;

import opensuite.core.SuiteContext;
import opensuite.core.ToolModule;
import opensuite.proxy.NewTabPage;
import opensuite.ui.Ui;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * DOM Invader: finds where a page of the built-in browser puts text of yours into itself in a way that can lead to DOM XSS. Switch it on,
 * put the canary into anything a page reads (a URL parameter or hash, a form field, a message), use the page, and each place the canary
 * reaches is listed with the page, the sink and the call stack. Detection only: the canary is plain text, nothing is injected but the script
 * that watches, and the script changes nothing about what a page does.
 */
public class DomInvaderTool implements ToolModule {

    /** The findings kept; the oldest go first. */
    static final int MAX_FINDINGS = 5_000;

    private final JCheckBox on = Ui.check("Instrument the built-in browser", false);
    private final JLabel status = Ui.label(" ");
    private final JTextField canaryField = Ui.field("", 14);
    private final List<DomFinding> findings = new ArrayList<>();
    private final Model model = new Model();
    private final JTable table = new JTable(model);
    private final JTextArea details = new JTextArea();
    private final JPanel root = new JPanel(new BorderLayout(0, 8));
    private DomInvaderController controller;
    private final Runnable opened = () -> SwingUtilities.invokeLater(this::browserOpened);
    private final Runnable closed = () -> SwingUtilities.invokeLater(this::browserClosed);

    @Override public String name() { return "DOM invader"; }
    @Override public Tab[] tabs() { return new Tab[]{ new Tab("DOM invader", root) }; }

    @Override public void init(SuiteContext ctx) {
        String canary = DomInvaderController.newCanary();
        controller = new DomInvaderController(canary, f -> SwingUtilities.invokeLater(() -> add(f)),
                () -> SwingUtilities.invokeLater(this::showStatus), System::currentTimeMillis, NewTabPage::nextId);
        canaryField.setText(canary);
        NewTabPage.listen(controller::onMessage);
        NewTabPage.watchChannel(opened, closed);
        build();
    }

    @Override public void shutdown() {
        if (controller == null) return;
        NewTabPage.unlisten(controller::onMessage);
        NewTabPage.unwatchChannel(opened, closed);
        controller.disable();
    }

    private void build() {
        root.setBorder(Ui.pad(10, 10, 10, 10));
        canaryField.setEditable(false);
        JButton copy = Ui.button("Copy", "Copy the canary to the clipboard");
        copy.addActionListener(e -> Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(canaryField.getText()), null));
        JButton clear = Ui.button("Clear", "Remove every finding");
        clear.addActionListener(e -> { findings.clear(); model.fireTableDataChanged(); details.setText(""); showStatus(); });
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        top.setOpaque(false);
        top.add(on);
        top.add(Ui.label("Canary:"));
        top.add(canaryField);
        top.add(copy);
        top.add(clear);
        JTextArea how = opensuite.ui.Sections.text("Switch on, then put the canary into anything a page reads: a URL parameter or hash, a form field. Use the page. "
                + "Each place the canary reaches a way of putting text into the page (innerHTML, document.write, an attribute that runs code, a script) is listed. "
                + "Pages already open are watched from now; the watching stays in a page until it is reloaded after switching off.");
        JPanel north = opensuite.ui.Sections.column(4, top, how, status);
        root.add(north, BorderLayout.NORTH);

        Ui.styleTable(table);
        Ui.distributeWidths(table, 90, 300, 150, 360);
        details.setEditable(false);
        details.setFont(Ui.PLAIN);
        details.setLineWrap(true);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, Ui.scroll(table), Ui.scroll(details));
        split.setDividerSize(1);
        Ui.balance(split, 0.6);
        root.add(split, BorderLayout.CENTER);

        on.addActionListener(e -> { if (on.isSelected()) switchOn(); else switchOff(); });
        table.getSelectionModel().addListSelectionListener(e -> showSelected());
        showStatus();
    }

    private void switchOn() {
        if (NewTabPage.connected()) controller.enable(DomInvaderTool::send);
        showStatus();
    }

    private void switchOff() {
        controller.disable();
        showStatus();
    }

    /** A browser was started while DOM Invader was on: it is watched from its first page. */
    private void browserOpened() {
        if (on.isSelected()) controller.enable(DomInvaderTool::send);
        showStatus();
    }

    private void browserClosed() {
        controller.closed();
        showStatus();
    }

    private static void send(String json) throws java.io.IOException {
        if (!NewTabPage.send(json)) throw new java.io.IOException("the browser is not open");
    }

    private void showStatus() {
        if (controller == null) return;
        status.setText(!on.isSelected() ? "Off."
                : !NewTabPage.connected() ? "On. The built-in browser is not open; it is watched when it starts."
                : "On. Watching " + controller.pages() + (controller.pages() == 1 ? " page or frame" : " pages and frames") + ". "
                  + findings.size() + (findings.size() == 1 ? " finding." : " findings.")
                  + (controller.dropped() > 0 ? " " + controller.dropped() + " reports were dropped: they were too large or came too fast." : "")
                  + (controller.overLimit() > 0 ? " " + controller.overLimit() + " pages were not watched: too many are open." : ""));
    }

    /** A finding reported by a page, on the event thread. */
    private void add(DomFinding f) {
        findings.add(f);
        if (findings.size() > MAX_FINDINGS) {
            findings.remove(0);
            model.fireTableDataChanged();                            // every row moved up
        } else {
            model.fireTableRowsInserted(findings.size() - 1, findings.size() - 1);   // the rows above, and the selection, stay as they are
        }
        showStatus();
    }

    int findingCount() { return findings.size(); }

    private void showSelected() {
        int row = table.getSelectedRow();
        if (row < 0 || row >= findings.size()) { details.setText(""); return; }
        DomFinding f = findings.get(table.convertRowIndexToModel(row));
        details.setText("Page: " + f.page() + "\nSink: " + f.sink() + "\n\nValue:\n" + f.value() + "\n\nCall stack:\n" + f.stack());
        details.setCaretPosition(0);
    }

    private final class Model extends AbstractTableModel {
        private final String[] cols = {"Time", "Page", "Sink", "Value"};
        private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss");
        @Override public int getRowCount() { return findings.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) {
            DomFinding f = findings.get(r);
            return switch (c) {
                case 0 -> clock.format(new Date(f.time()));
                case 1 -> opensuite.ui.Untrusted.text(f.page());
                case 2 -> opensuite.ui.Untrusted.text(f.sink());
                default -> opensuite.ui.Untrusted.text(f.value().replace('\n', ' '));
            };
        }
    }
}
