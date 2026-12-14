import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Insets;
import java.nio.file.Path;
import javax.swing.BorderFactory;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.border.TitledBorder;

/**
 * Pannello di anteprima affiancata (Prima vs Dopo) integrato nel form principale
 * per visualizzare il testo MIDI/KAR prima e dopo la correzione degli a capo 0D/0A.
 */
public class TextPreviewPanel extends JPanel {

    private static final String PLACEHOLDER = "Seleziona un file nella tabella dei risultati (o scegli un singolo file) per vedere l'anteprima del testo.";

    private final JLabel infoLabel = new JLabel(PLACEHOLDER);
    private final JCheckBox chkMarkers = new JCheckBox("Mostra [0D]/[0A]", false);
    private final JCheckBox chkWrap = new JCheckBox("A capo automatico", false);
    private final JTextArea beforeArea = new JTextArea();
    private final JTextArea afterArea = new JTextArea();
    private final TitledBorder beforeBorder = BorderFactory.createTitledBorder("Prima (originale)");
    private final TitledBorder afterBorder = BorderFactory.createTitledBorder("Dopo (corretto)");
    private final JScrollPane leftScroll;
    private final JScrollPane rightScroll;

    private MidiFixer.PreviewData currentPreview;

    public TextPreviewPanel() {
        super(new BorderLayout(6, 6));
        setBorder(BorderFactory.createTitledBorder("Anteprima testo"));

        Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 13);
        configureTextArea(beforeArea, mono,
                "Testo visualizzato prima della correzione (ogni 0D e ogni 0A va a capo)");
        configureTextArea(afterArea, mono,
                "Testo visualizzato dopo la correzione");

        leftScroll = new JScrollPane(beforeArea);
        leftScroll.setBorder(beforeBorder);

        rightScroll = new JScrollPane(afterArea);
        rightScroll.setBorder(afterBorder);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftScroll, rightScroll);
        split.setResizeWeight(0.5);
        split.setContinuousLayout(true);

        JPanel topBar = new JPanel(new BorderLayout(8, 0));
        infoLabel.setForeground(new Color(80, 80, 80));
        topBar.add(infoLabel, BorderLayout.CENTER);

        JPanel controls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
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
        controls.add(chkMarkers);
        controls.add(chkWrap);
        topBar.add(controls, BorderLayout.EAST);

        add(topBar, BorderLayout.NORTH);
        add(split, BorderLayout.CENTER);
    }

    private void configureTextArea(JTextArea area, Font font, String tooltip) {
        area.setEditable(false);
        area.setFont(font);
        area.setMargin(new Insets(5, 7, 5, 7));
        area.setBackground(Color.WHITE);
        area.setForeground(new Color(25, 25, 25));
        area.setToolTipText(tooltip);
    }

    public void clearPreview() {
        currentPreview = null;
        infoLabel.setText(PLACEHOLDER);
        infoLabel.setToolTipText(null);
        infoLabel.setForeground(new Color(80, 80, 80));
        beforeBorder.setTitle("Prima (originale)");
        afterBorder.setTitle("Dopo (corretto)");
        leftScroll.repaint();
        rightScroll.repaint();
        beforeArea.setText("");
        afterArea.setText("");
    }

    public void showError(Path file, String message) {
        currentPreview = null;
        String name = (file != null && file.getFileName() != null) ? file.getFileName().toString() : "";
        infoLabel.setText((name.isEmpty() ? "" : name + " — ") + message);
        infoLabel.setToolTipText(file != null ? file.toAbsolutePath().toString() : null);
        infoLabel.setForeground(new Color(190, 0, 0));
        beforeBorder.setTitle("Prima (originale)");
        afterBorder.setTitle("Dopo (corretto)");
        leftScroll.repaint();
        rightScroll.repaint();
        beforeArea.setText("");
        afterArea.setText("");
    }

    public void showPreview(Path file, MidiFixer.PreviewData data, MidiFixer.Options options) {
        this.currentPreview = data;
        String fileName = (file != null && file.getFileName() != null) ? file.getFileName().toString() : "";
        String targetLabel = (options.targetByte == MidiFixer.CR) ? "0D (CR)" : "0A (LF)";

        String summary;
        if (data.eventCount == 0) {
            summary = fileName + " — Nessun meta-evento testo/lyric con i filtri attuali";
            infoLabel.setForeground(new Color(80, 80, 80));
        } else if (data.fixResult.totalFixes() > 0) {
            summary = fileName + " — Correzioni: " + data.fixResult.totalFixes()
                    + " (" + CommandLine.formatDetails(data.fixResult) + ")"
                    + " | Righe: " + data.beforeLines + " -> " + data.afterLines
                    + " | Target: " + targetLabel;
            infoLabel.setForeground(new Color(0, 115, 0));
        } else {
            summary = fileName + " — Nessuna correzione necessaria | Righe: " + data.beforeLines;
            infoLabel.setForeground(new Color(80, 80, 80));
        }
        infoLabel.setText(summary);
        infoLabel.setToolTipText(file != null ? file.toAbsolutePath().toString() : null);

        beforeBorder.setTitle("Prima (originale - " + data.beforeLines + " righe)");
        afterBorder.setTitle("Dopo (corretto - " + data.afterLines + " righe)");
        leftScroll.repaint();
        rightScroll.repaint();
        refreshText();
    }

    private void refreshText() {
        if (currentPreview == null) {
            return;
        }
        boolean markers = chkMarkers.isSelected();
        if (currentPreview.eventCount == 0) {
            String empty = "(Nessun testo Lyric/Text presente)";
            beforeArea.setText(empty);
            afterArea.setText(empty);
        } else {
            beforeArea.setText(markers ? currentPreview.beforeMarkers : currentPreview.beforeText);
            afterArea.setText(markers ? currentPreview.afterMarkers : currentPreview.afterText);
        }
        beforeArea.setCaretPosition(0);
        afterArea.setCaretPosition(0);
    }
}
