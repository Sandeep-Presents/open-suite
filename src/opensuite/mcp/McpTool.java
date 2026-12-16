package opensuite.mcp;

import opensuite.core.HttpClient;
import opensuite.core.HttpMessage;
import opensuite.core.Issue;
import opensuite.core.SuiteContext;
import opensuite.core.ToolModule;
import opensuite.ui.MessageEditor;
import opensuite.ui.Ui;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

/**
 * MCP: connect to a Model Context Protocol server, look at what it offers, call it by hand, and review it. The protocol is
 * {@link McpClient}, the connection is {@link McpSession}, the checks are {@link McpReview}; this is the page.
 *
 * <p>Nothing is sent until a button is pressed: Connect sends the handshake and the three lists, Call sends the one call, and the
 * Origin check sends one request.
 */
public final class McpTool implements ToolModule {

    private SuiteContext ctx;
    private McpSession session;

    private final JTextField url = Ui.field("", 40);
    private final JTextArea headers = new JTextArea(2, 40);
    private final JButton connect = Ui.primaryButton("Connect", "Connect to the server and list what it offers");
    private final JLabel status = Ui.label(" "), reviewStatus = Ui.label(" "), logStatus = Ui.label(" ");
    private final JButton cancel = Ui.button("Cancel", "Stop the request that is out");
    /** The session whose request is out, for Cancel. */
    private volatile McpSession active;

    private final JComboBox<McpItem.Kind> kind = Ui.combo(McpItem.Kind.values());
    private final DefaultListModel<McpItem> itemModel = new DefaultListModel<>();
    private final JList<McpItem> itemList = new JList<>(itemModel);
    private final JTextArea details = new JTextArea(6, 40), arguments = new JTextArea(4, 40), result = new JTextArea(8, 40);
    private final JButton invoke = Ui.primaryButton("Call", "Send this call to the server");

    private final FindingModel findingModel = new FindingModel();
    private final JTable findingTable = new JTable(findingModel);
    private final JTextArea findingDetail = new JTextArea(5, 40);
    private final JButton originCheck = Ui.button("Check Origin handling", "Send one request with a hostile Origin header and see whether the server accepts it");
    private final JButton addIssue = Ui.button("Add to issues", "Add the selected finding to the project's issues");

    private final LogModel logModel = new LogModel();
    private final JTable logTable = new JTable(logModel);
    private final MessageEditor reqView = new MessageEditor(null, MessageEditor.REQUEST, false);
    private final MessageEditor resView = new MessageEditor(null, MessageEditor.RESPONSE, false);
    private final JButton toRepeater = Ui.button("Send to Repeater", "Open the selected request in Repeater");

    private final JPanel explore = new JPanel(new BorderLayout(0, 6));
    private final JPanel review = new JPanel(new BorderLayout(0, 6));
    private final JPanel log = new JPanel(new BorderLayout(0, 6));
    private final JPanel root = new JPanel(new BorderLayout(0, 6));

    public McpTool() {
        build();
        setStatus("Not connected. Enter the address of an MCP server (Streamable HTTP) and press Connect on the Explore tab. Nothing is sent until you do.");
    }

    /** The one status line, shown on all three tabs, so a result is seen wherever its button is. */
    private void setStatus(String text) {
        for (JLabel l : new JLabel[]{status, reviewStatus, logStatus}) l.setText(text);
    }

    @Override public String name() { return "mcp"; }

    @Override public Tab[] tabs() {
        return new Tab[]{ new Tab("Explore", explore), new Tab("Review", review), new Tab("Log", log) };
    }

    @Override public boolean alwaysTabbed() { return true; }

    @Override public void init(SuiteContext ctx) { this.ctx = ctx; }

    // ---- building the page ----

    private void build() {
        headers.setFont(Ui.MONO);
        headers.setToolTipText("One header per line, as Name: value, sent with every request (for example Authorization: Bearer ...)");
        JPanel bar = new JPanel(new BorderLayout(6, 4));
        JPanel top = new JPanel(new BorderLayout(6, 0));
        top.add(Ui.label("Server address"), BorderLayout.WEST);
        top.add(url, BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(connect);
        buttons.add(cancel);
        top.add(buttons, BorderLayout.EAST);
        cancel.setEnabled(false);
        cancel.addActionListener(e -> { McpSession s = active; if (s != null) s.client().cancel(); });
        JPanel hdr = new JPanel(new BorderLayout(6, 0));
        hdr.add(Ui.label("Headers"), BorderLayout.WEST);
        hdr.add(Ui.scroll(headers), BorderLayout.CENTER);
        bar.add(top, BorderLayout.NORTH);
        bar.add(hdr, BorderLayout.CENTER);
        bar.add(status, BorderLayout.SOUTH);
        connect.addActionListener(e -> connectInBackground());
        url.addActionListener(e -> connectInBackground());

        // Explore
        for (JTextArea a : new JTextArea[]{details, arguments, result}) { a.setFont(Ui.MONO); a.setLineWrap(true); }
        details.setEditable(false);
        result.setEditable(false);
        itemList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        itemList.addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) showItem(); });
        itemList.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean foc) {
                return super.getListCellRendererComponent(l, v instanceof McpItem m ? m.name() : v, i, sel, foc);
            }
        });
        kind.addActionListener(e -> { fillItems(); showItem(); });
        JPanel left = new JPanel(new BorderLayout(0, 4));
        left.add(kind, BorderLayout.NORTH);
        left.add(Ui.scroll(itemList), BorderLayout.CENTER);
        JPanel right = new JPanel(new GridLayout(3, 1, 0, 6));
        right.add(titled("Description and schema", details));
        JPanel call = new JPanel(new BorderLayout(0, 4));
        call.add(titled("Arguments (a JSON object)", arguments), BorderLayout.CENTER);
        call.add(invoke, BorderLayout.SOUTH);
        right.add(call);
        right.add(titled("Result", result));
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right);
        split.setDividerSize(1);
        explore.add(split, BorderLayout.CENTER);
        invoke.setEnabled(false);
        invoke.addActionListener(e -> invokeInBackground());

        // Review
        findingTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        Ui.styleTable(findingTable);
        findingTable.getSelectionModel().addListSelectionListener(e -> showFinding());
        findingDetail.setEditable(false);
        findingDetail.setLineWrap(true);
        findingDetail.setWrapStyleWord(true);
        JPanel reviewButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        reviewButtons.add(originCheck);
        reviewButtons.add(addIssue);
        JPanel reviewTop = new JPanel(new BorderLayout(0, 4));
        reviewTop.add(reviewButtons, BorderLayout.NORTH);
        reviewTop.add(reviewStatus, BorderLayout.SOUTH);
        review.add(reviewTop, BorderLayout.NORTH);
        JSplitPane rs = new JSplitPane(JSplitPane.VERTICAL_SPLIT, Ui.scroll(findingTable), Ui.scroll(findingDetail));
        rs.setDividerSize(1);
        review.add(rs, BorderLayout.CENTER);
        originCheck.setEnabled(false);
        addIssue.setEnabled(false);
        originCheck.addActionListener(e -> originInBackground());
        addIssue.addActionListener(e -> addSelectedIssue());

        // Log
        logTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        Ui.styleTable(logTable);
        logTable.getSelectionModel().addListSelectionListener(e -> showExchange());
        JPanel logButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        logButtons.add(toRepeater);
        toRepeater.setEnabled(false);
        toRepeater.addActionListener(e -> sendToRepeater());
        opensuite.ui.MessagePair pair = new opensuite.ui.MessagePair(reqView, resView);
        JSplitPane ls = new JSplitPane(JSplitPane.VERTICAL_SPLIT, Ui.scroll(logTable), pair);
        ls.setDividerSize(1);
        JPanel logTop = new JPanel(new BorderLayout(0, 4));
        logTop.add(logButtons, BorderLayout.NORTH);
        logTop.add(logStatus, BorderLayout.SOUTH);
        log.add(logTop, BorderLayout.NORTH);
        log.add(ls, BorderLayout.CENTER);

        // The address bar is above the tabs, so it is part of Explore, the first tab.
        explore.add(bar, BorderLayout.NORTH);
    }

    private static JComponent titled(String title, JTextArea area) {
        JPanel p = new JPanel(new BorderLayout());
        p.add(Ui.bold(" " + title), BorderLayout.NORTH);
        p.add(Ui.scroll(area), BorderLayout.CENTER);
        return p;
    }

    // ---- connecting ----

    /**
     * Connect with this address and these header lines, and show what the server offers. Blocks until it is done, so the buttons call it
     * from a worker thread. Returns what is said in the status line: either the summary or why it did not work.
     */
    String connectNow(String address, String headerText) {
        List<String> lines = new ArrayList<>();
        for (String l : headerText.split("\r?\n")) if (!l.isBlank()) lines.add(l.strip());
        McpSession s;
        try {
            HttpClient.Options o = new HttpClient.Options();
            if (ctx != null) { o.session = ctx.sessions(); o.sessionTool = "mcp"; }
            s = new McpSession(address, lines, o);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        active = s;
        try {
            s.connect();
        } catch (McpException e) {
            onEdt(() -> { session = s; refresh(); });
            return "Could not connect: " + e.getMessage() + ". The lists are empty.";
        } finally {
            if (active == s) active = null;
        }
        onEdt(() -> { session = s; refresh(); });
        ServerInfo i = s.info();
        return "Connected to " + (i.name().isEmpty() ? "the server" : i.name() + (i.version().isEmpty() ? "" : " " + i.version()))
                + ": " + s.items(McpItem.Kind.TOOL).size() + " tools, " + s.items(McpItem.Kind.RESOURCE).size() + " resources, "
                + s.items(McpItem.Kind.PROMPT).size() + " prompts, " + s.findings().size() + " findings. Nothing has been called: pick an item and press its button.";
    }

    private void connectInBackground() {
        if (!connect.isEnabled()) return;
        String address = url.getText(), headerText = headers.getText();
        connect.setEnabled(false);
        cancel.setEnabled(true);
        setStatus("Connecting...");
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() { return connectNow(address, headerText); }
            @Override protected void done() {
                connect.setEnabled(true);
                cancel.setEnabled(false);
                try { setStatus(get()); } catch (Exception e) { setStatus("Could not connect: " + e.getMessage()); }
            }
        }.execute();
    }

    private static void onEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) { r.run(); return; }
        try { SwingUtilities.invokeAndWait(r); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private void refresh() {
        fillItems();
        findingModel.set(session == null ? List.of() : session.findings());
        logModel.set(session == null ? List.of() : session.client().exchanges());
        boolean on = session != null && session.info() != null;
        originCheck.setEnabled(on);
        showItem();
        if (findingModel.getRowCount() > 0) findingTable.setRowSelectionInterval(0, 0); else findingDetail.setText("");
    }

    private void fillItems() {
        itemModel.clear();
        if (session != null) for (McpItem m : session.items((McpItem.Kind) kind.getSelectedItem())) itemModel.addElement(m);
        invoke.setText(switch ((McpItem.Kind) kind.getSelectedItem()) { case TOOL -> "Call"; case RESOURCE -> "Read"; case PROMPT -> "Get"; });
        if (!itemModel.isEmpty()) itemList.setSelectedIndex(0);
    }

    private void showItem() {
        McpItem m = itemList.getSelectedValue();
        invoke.setEnabled(m != null);
        arguments.setEnabled(m != null && m.kind() != McpItem.Kind.RESOURCE);
        if (m == null) { details.setText(""); return; }
        invoke.setText(switch (m.kind()) { case TOOL -> "Call tool \"" + m.name() + "\""; case RESOURCE -> "Read resource \"" + m.name() + "\""; case PROMPT -> "Get prompt \"" + m.name() + "\""; });
        details.setText(m.description() + "\n\n" + (m.kind() == McpItem.Kind.RESOURCE ? "Address: " : m.kind() == McpItem.Kind.TOOL ? "Input schema:\n" : "Arguments:\n") + m.detail());
        details.setCaretPosition(0);
    }

    // ---- calling ----

    private void invokeInBackground() {
        McpItem m = itemList.getSelectedValue();
        McpSession s = session;
        if (m == null || s == null) return;
        String args = arguments.getText();
        invoke.setEnabled(false);
        cancel.setEnabled(true);
        active = s;
        result.setText("Waiting for the server...");
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() throws Exception { return s.invoke(m, args); }
            @Override protected void done() {
                String shown;
                try {
                    shown = get();
                    if (shown.contains("\"isError\":true")) shown = "The tool reported an error (isError is true):\n\n" + shown;
                } catch (Exception e) { shown = e.getCause() == null ? e.getMessage() : e.getCause().getMessage(); }
                if (active == s) active = null;
                cancel.setEnabled(false);
                if (s != session) return;        // the person connected elsewhere while this was out: it is not theirs to show now
                result.setText(shown);
                invoke.setEnabled(itemList.getSelectedValue() != null);
                logModel.set(s.client().exchanges());
            }
        }.execute();
    }

    private void originInBackground() {
        McpSession s = session;
        if (s == null) return;
        originCheck.setEnabled(false);
        cancel.setEnabled(true);
        active = s;
        new SwingWorker<McpReview.Finding, Void>() {
            @Override protected McpReview.Finding doInBackground() throws Exception { return s.checkOrigin(); }
            @Override protected void done() {
                String said;
                try { said = get() == null ? "The server refused or ignored the hostile Origin." : "The server accepted a hostile Origin: see the new finding."; }
                catch (Exception e) { said = "The check could not run: " + (e.getCause() == null ? e.getMessage() : e.getCause().getMessage()); }
                if (active == s) active = null;
                cancel.setEnabled(false);
                if (s != session) return;
                setStatus(said);
                findingModel.set(s.findings());
                logModel.set(s.client().exchanges());
                originCheck.setEnabled(true);
            }
        }.execute();
    }

    // ---- review and log ----

    private void showFinding() {
        int r = findingTable.getSelectedRow();
        McpReview.Finding f = r < 0 ? null : findingModel.at(r);
        addIssue.setEnabled(f != null && ctx != null);
        findingDetail.setText(f == null ? "" : f.title() + "  (" + f.severity().label() + ", " + f.confidence().label() + ")\n" + f.where() + "\n\n" + f.detail());
        findingDetail.setCaretPosition(0);
    }

    private void addSelectedIssue() {
        int r = findingTable.getSelectedRow();
        if (r < 0 || ctx == null || session == null) return;
        McpReview.Finding f = findingModel.at(r);
        // Only the Origin finding has a request of its own to show; the others come from the lists, and the first request carries the credentials.
        McpClient.Exchange x = f.title().contains("Origin") ? session.originExchange() : null;
        boolean added = ctx.addIssue(new Issue("MCP: " + f.title(), f.severity(), f.confidence(), session.client().service(), session.client().path(),
                null, f.where() + "\n\n" + f.detail(), "", "", x == null ? null : x.request(), x == null ? null : x.response()));
        setStatus(added ? "Added to the issues." : "That finding is already among the issues.");
    }

    private void showExchange() {
        int r = logTable.getSelectedRow();
        McpClient.Exchange x = r < 0 ? null : logModel.at(r);
        toRepeater.setEnabled(x != null && ctx != null);
        if (x == null) return;
        reqView.setMessage(x.service(), x.request());
        resView.setMessage(x.service(), x.response() == null ? new HttpMessage(new byte[0]) : x.response(), x.request());
    }

    private void sendToRepeater() {
        int r = logTable.getSelectedRow();
        if (r < 0 || ctx == null) return;
        McpClient.Exchange x = logModel.at(r);
        ctx.sendTo("repeater", x.service(), x.request(), x.response(), "MCP " + x.method());
    }

    // ---- what the tests look at ----

    int itemCount() { return itemModel.size(); }
    int findingCount() { return findingModel.getRowCount(); }
    int logCount() { return logModel.getRowCount(); }

    // ---- table models ----

    private static final class FindingModel extends AbstractTableModel {
        private List<McpReview.Finding> rows = List.of();
        void set(List<McpReview.Finding> r) { rows = List.copyOf(r); fireTableDataChanged(); }
        McpReview.Finding at(int i) { return rows.get(i); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return 4; }
        @Override public String getColumnName(int c) { return new String[]{"Severity", "Confidence", "Finding", "Where"}[c]; }
        @Override public Object getValueAt(int r, int c) {
            McpReview.Finding f = rows.get(r);
            return switch (c) { case 0 -> f.severity().label(); case 1 -> f.confidence().label(); case 2 -> f.title(); default -> f.where(); };
        }
    }

    private static final class LogModel extends AbstractTableModel {
        private List<McpClient.Exchange> rows = List.of();
        void set(List<McpClient.Exchange> r) { rows = List.copyOf(r); fireTableDataChanged(); }
        McpClient.Exchange at(int i) { return rows.get(i); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return 4; }
        @Override public String getColumnName(int c) { return new String[]{"#", "Method", "Status", "Time (ms)"}[c]; }
        @Override public Object getValueAt(int r, int c) {
            McpClient.Exchange x = rows.get(r);
            return switch (c) {
                case 0 -> r + 1;
                case 1 -> x.method();
                case 2 -> x.response() == null ? x.error() : String.valueOf(x.response().statusCode());
                default -> x.millis();
            };
        }
    }
}
