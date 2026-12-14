import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Frame;
import java.awt.Insets;
import java.awt.event.KeyEvent;
import java.nio.file.Path;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.KeyStroke;

/**
 * Finestra di anteprima affiancata (Prima vs Dopo) di come viene visualizzato
 * il testo MIDI/KAR su player/tastiere sensibili al doppio a capo 0D 0A.
 */
public class TextPreviewDialog extends JDialog {

    private final MidiFixer.PreviewData preview;
    private final JTextArea beforeArea = new JTextArea();
    private final JTextArea afterArea = new JTextArea();
    private final JCheckBox chkMarkers = new JCheckBox("Mostra marcatori [0D] / [0A]", false);
    private final JCheckBox chkWrap = new JCheckBox("A capo automatico", false);

    public TextPreviewDialog(Frame owner, Path file, MidiFixer.PreviewData preview, MidiFixer.Options options) {
        super(owner, "Anteprima testo - " + file.getFileName().toString(), true);
        this.preview = preview;

        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setMinimumSize(new Dimension(760, 480));
        setPreferredSize(new Dimension(960, 620));

        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        root.add(buildHeader(file, preview, options), BorderLayout.NORTH);
        root.add(buildSplitPane(preview), BorderLayout.CENTER);
        root.add(buildFooter(), BorderLayout.SOUTH);

        setContentPane(root);
        refreshText();

        // Chiudi con ESC
        getRootPane().registerKeyboardAction(
                e -> dispose(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);

        pack();
        setLocationRelativeTo(owner);
    }

    private JPanel buildHeader(Path file, MidiFixer.PreviewData data, MidiFixer.Options options) {
        JPanel header = new JPanel(new BorderLayout(4, 2));
        header.setBorder(BorderFactory.createEmptyBorder(0, 2, 4, 2));

        JLabel fileLabel = new JLabel("File: " + file.toAbsolutePath().toString());
        fileLabel.setFont(fileLabel.getFont().deriveFont(Font.BOLD));
        fileLabel.setToolTipText(file.toAbsolutePath().toString());

        String targetLabel = (options.targetByte == MidiFixer.CR) ? "0D (CR)" : "0A (LF)";
        String summary;
        if (data.eventCount == 0) {
            summary = "Nessun meta-evento testo/lyric trovato con i filtri attuali.";
        } else if (data.fixResult.totalFixes() > 0) {
            summary = "Correzioni: " + data.fixResult.totalFixes()
                    + " (" + CommandLine.formatDetails(data.fixResult) + ")"
                    + "  |  Righe: " + data.beforeLines + " -> " + data.afterLines
                    + "  |  Target: " + targetLabel;
        } else {
            summary = "Nessun doppio a capo da correggere"
                    + "  |  Righe: " + data.beforeLines
                    + "  |  Eventi testo/lyric: " + data.eventCount;
        }
        JLabel summaryLabel = new JLabel(summary);
        summaryLabel.setForeground(data.fixResult.totalFixes() > 0
                ? new Color(0, 115, 0) : new Color(80, 80, 80));

        header.add(fileLabel, BorderLayout.NORTH);
        header.add(summaryLabel, BorderLayout.SOUTH);
        return header;
    }

    private JSplitPane buildSplitPane(MidiFixer.PreviewData data) {
        Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 13);
        configureTextArea(beforeArea, mono,
                "Testo visualizzato prima della correzione (ogni 0D e ogni 0A va a capo)");
        configureTextArea(afterArea, mono,
                "Testo visualizzato dopo la correzione (coppie 0D 0A / 0A 0D ridotte a un solo a capo)");

        JScrollPane leftScroll = new JScrollPane(beforeArea);
        leftScroll.setBorder(BorderFactory.createTitledBorder(
                "Prima (originale - " + data.beforeLines + " righe)"));

        JScrollPane rightScroll = new JScrollPane(afterArea);
        rightScroll.setBorder(BorderFactory.createTitledBorder(
                "Dopo (corretto - " + data.afterLines + " righe)"));

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftScroll, rightScroll);
        split.setResizeWeight(0.5);
        split.setContinuousLayout(true);
        return split;
    }

    private void configureTextArea(JTextArea area, Font font, String tooltip) {
        area.setEditable(false);
        area.setFont(font);
        area.setMargin(new Insets(6, 8, 6, 8));
        area.setBackground(Color.WHITE);
        area.setForeground(new Color(25, 25, 25));
        area.setToolTipText(tooltip);
    }

    private JPanel buildFooter() {
        JPanel footer = new JPanel(new BorderLayout(8, 0));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        chkMarkers.setToolTipText("Mostra [0D] e [0A] prima di ogni ritorno a capo per ispezionare i caratteri");
        chkWrap.setToolTipText("Attiva o disattiva l'andata a capo automatica per le righe lunghe");
        chkMarkers.addActionListener(e -> refreshText());
        chkWrap.addActionListener(e -> {
            boolean wrap = chkWrap.isSelected();
            beforeArea.setLineWrap(wrap);
            beforeArea.setWrapStyleWord(wrap);
            afterArea.setLineWrap(wrap);
            afterArea.setWrapStyleWord(wrap);
        });
        left.add(chkMarkers);
        left.add(chkWrap);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        JButton btnClose = new JButton("Chiudi");
        btnClose.setToolTipText("Chiude la finestra di anteprima (ESC)");
        btnClose.addActionListener(e -> dispose());
        right.add(btnClose);
        getRootPane().setDefaultButton(btnClose);

        footer.add(left, BorderLayout.WEST);
        footer.add(right, BorderLayout.EAST);
        return footer;
    }

    private void refreshText() {
        boolean markers = chkMarkers.isSelected();
        if (preview.eventCount == 0) {
            String empty = "(Nessun testo Lyric/Text presente)";
            beforeArea.setText(empty);
            afterArea.setText(empty);
        } else {
            beforeArea.setText(markers ? preview.beforeMarkers : preview.beforeText);
            afterArea.setText(markers ? preview.afterMarkers : preview.afterText);
        }
        beforeArea.setCaretPosition(0);
        afterArea.setCaretPosition(0);
    }
}
