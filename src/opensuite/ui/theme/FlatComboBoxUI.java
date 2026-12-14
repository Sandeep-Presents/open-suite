package opensuite.ui.theme;

import opensuite.ui.Theme;

import javax.swing.*;
import javax.swing.border.Border;
import javax.swing.plaf.ComponentUI;
import javax.swing.plaf.basic.BasicComboBoxUI;
import javax.swing.plaf.basic.BasicComboPopup;
import javax.swing.plaf.basic.ComboPopup;
import java.awt.*;
import java.awt.geom.Path2D;

/** A flat combo box: rounded outline, a chevron instead of a bevelled arrow button, plain popup. */
public class FlatComboBoxUI extends BasicComboBoxUI {

    public static ComponentUI createUI(JComponent c) { return new FlatComboBoxUI(); }

    @Override protected void installDefaults() {
        super.installDefaults();
        comboBox.setOpaque(false);
    }

    @Override protected JButton createArrowButton() {
        JButton b = new JButton() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(comboBox.isEnabled() ? Theme.TEXT : Theme.MUTED);
                g2.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                int cx = getWidth() / 2, cy = getHeight() / 2;
                Path2D p = new Path2D.Float();
                p.moveTo(cx - 3, cy - 2);
                p.lineTo(cx + 1, cy + 2.2);
                p.lineTo(cx + 5, cy - 2);
                g2.draw(p);
                g2.dispose();
            }
        };
        b.setContentAreaFilled(false);
        b.setBorder(BorderFactory.createEmptyBorder());
        b.setFocusable(false);
        b.setPreferredSize(new Dimension(20, 20));
        return b;
    }

    /** The chosen value starts 6px in (7 with the renderer's own pixel), whatever the padding. */
    @Override protected Rectangle rectangleForCurrentValue() {
        Rectangle r = super.rectangleForCurrentValue();
        int right = r.x + r.width;
        r.x = 6;
        r.width = Math.max(0, right - 6);
        return r;
    }

    /**
     * The chosen value is written plainly on the field's ground. Swing paints it in
     * the selection colour while the box has the focus, which filled every focused
     * drop-down with a block of blue; the focus is shown by the outline instead.
     * A disabled box writes it in the disabled colour, on the disabled ground.
     */
    @Override public void paintCurrentValue(Graphics g, Rectangle bounds, boolean hasFocus) {
        @SuppressWarnings("unchecked")
        ListCellRenderer<Object> r = (ListCellRenderer<Object>) comboBox.getRenderer();
        Component c = r.getListCellRendererComponent(listBox, comboBox.getSelectedItem(), -1, false, false);
        c.setFont(comboBox.getFont());
        boolean on = comboBox.isEnabled();
        c.setForeground(on ? Theme.TEXT : Theme.DISABLED_TEXT);
        c.setBackground(on ? Theme.FIELD_BG : Theme.SURFACE);
        // The renderer's list padding is for the popup; in the box the value sits on the box's own inset.
        Border was = c instanceof JComponent jc ? jc.getBorder() : null;
        if (c instanceof JComponent jc && !(c instanceof JPanel)) jc.setBorder(BorderFactory.createEmptyBorder());
        currentValuePane.paintComponent(g, c, comboBox, bounds.x, bounds.y, bounds.width, bounds.height, c instanceof JPanel);
        if (c instanceof JComponent jc && !(c instanceof JPanel)) jc.setBorder(was);
    }

    /** Never shorter than a text field, so a drop-down and a field on one row are the same height. */
    @Override public Dimension getPreferredSize(JComponent c) {
        Dimension d = super.getPreferredSize(c);
        return new Dimension(d.width, Math.max(d.height, opensuite.ui.Ui.tall(22)));
    }

    @Override public Dimension getMinimumSize(JComponent c) {
        Dimension d = super.getMinimumSize(c);
        return new Dimension(d.width, Math.max(d.height, opensuite.ui.Ui.tall(22)));
    }

    @Override public void paintCurrentValueBackground(Graphics g, Rectangle bounds, boolean hasFocus) {
        g.setColor(comboBox.isEnabled() ? Theme.FIELD_BG : Theme.SURFACE);
        g.fillRect(bounds.x, bounds.y, bounds.width, bounds.height);
    }

    @Override public void paint(Graphics g, JComponent c) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(c.isEnabled() ? Theme.FIELD_BG : Theme.SURFACE);
        g2.fillRoundRect(0, 0, c.getWidth(), c.getHeight(), Theme.RADIUS * 2, Theme.RADIUS * 2);
        g2.dispose();
        super.paint(g, c);
    }

    @Override protected ComboPopup createPopup() {
        BasicComboPopup p = new BasicComboPopup(comboBox) {
            @Override protected void configurePopup() {
                super.configurePopup();
                setBorder(BorderFactory.createLineBorder(Theme.BORDER));
            }
            @Override protected void configureList() {
                super.configureList();
                list.setSelectionBackground(Theme.ACCENT_LIGHT);
                list.setSelectionForeground(Theme.TEXT);
                list.setBorder(BorderFactory.createEmptyBorder(4, 0, 4, 0));
                list.setFixedCellHeight(-1);
            }
        };
        return p;
    }
}
