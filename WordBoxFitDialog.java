import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Insets;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Window;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.JTextPane;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.text.BadLocationException;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;

/**
 * Dialog per incastrare un testo caricato (.txt o incollato) nelle parole '?'
 * di un file MIDI in formato M-Live WORDBOX in base alla lunghezza delle parole.
 */
public class WordBoxFitDialog extends JDialog {

    public interface SaveCallback {
        boolean onSave(byte[] updatedMidiBytes);
    }

    private final byte[] originalMidiBytes;
    private final SaveCallback saveCallback;

    private final JButton btnLoadTxt = new JButton("Carica testo (.txt)...");
    private final JCheckBox chkAllowNear = new JCheckBox("Accetta lunghezza simile (±1/2 car.)", true);
    private final JButton btnRefit = new JButton("Ricalcola incastro");
    private final JLabel statsLabel = new JLabel("Carica un file .txt o incolla il testo a sinistra per vedere l'incastro.");

    private static final SimpleAttributeSet STYLE_NORMAL = new SimpleAttributeSet();
    private static final SimpleAttributeSet STYLE_QUESTION_MARK = new SimpleAttributeSet();
    static {
        StyleConstants.setForeground(STYLE_NORMAL, new Color(25, 25, 25));
        StyleConstants.setBold(STYLE_NORMAL, false);
        StyleConstants.setForeground(STYLE_QUESTION_MARK, new Color(180, 0, 0));
        StyleConstants.setBackground(STYLE_QUESTION_MARK, new Color(255, 235, 130));
        StyleConstants.setBold(STYLE_QUESTION_MARK, true);
    }

    private final JTextArea inputArea = new JTextArea();
    private final JTextPane previewArea = new JTextPane();
    private JScrollPane rightScroll;
    private final JButton btnSave = new JButton("Applica");
    private final JButton btnClose = new JButton("Chiudi");

    private final Timer recomputeTimer;
    private MidiFixer.WordBoxFitResult lastResult;
    private File lastDirectory;
    private int lastEditOffset = -1;

    public WordBoxFitDialog(Window owner, String fileName, byte[] midiBytes, SaveCallback saveCallback) {
        super(owner, "Incastra testo su WORDBOX (?) - " + fileName, ModalityType.APPLICATION_MODAL);
        this.originalMidiBytes = midiBytes;
        this.saveCallback = saveCallback;

        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setMinimumSize(new Dimension(780, 500));
        setPreferredSize(new Dimension(960, 620));

        Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 13);
        inputArea.setFont(mono);
        inputArea.setMargin(new Insets(6, 8, 6, 8));
        inputArea.setLineWrap(true);
        inputArea.setWrapStyleWord(true);
        inputArea.setToolTipText("Incolla qui il testo della canzone oppure usa 'Carica testo (.txt)...'");

        previewArea.setEditable(false);
        previewArea.setFont(mono);
        previewArea.setMargin(new Insets(6, 8, 6, 8));
        previewArea.setBackground(new Color(248, 249, 250));
        previewArea.setForeground(new Color(25, 25, 25));

        recomputeTimer = new Timer(250, e -> recomputeFit());
        recomputeTimer.setRepeats(false);

        buildUI();
        wireActions();
        showInitialMaskPreview();

        pack();
        setLocationRelativeTo(owner);
    }

    private void buildUI() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JPanel topControls = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        chkAllowNear.setToolTipText("Se attivo, consente di incastrare anche parole che differiscono di 1-2 caratteri (es. apostrofi o punteggiatura)");
        topControls.add(btnLoadTxt);
        topControls.add(chkAllowNear);
        topControls.add(btnRefit);

        JPanel north = new JPanel(new BorderLayout(4, 6));
        north.add(topControls, BorderLayout.NORTH);
        statsLabel.setForeground(new Color(45, 45, 45));
        north.add(statsLabel, BorderLayout.SOUTH);
        root.add(north, BorderLayout.NORTH);

        JScrollPane leftScroll = new JScrollPane(inputArea);
        leftScroll.setBorder(BorderFactory.createTitledBorder("Testo canzone (.txt o incolla qui)"));
        rightScroll = new JScrollPane(previewArea);
        rightScroll.setBorder(BorderFactory.createTitledBorder("Anteprima WORDBOX incastrato"));

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftScroll, rightScroll);
        split.setResizeWeight(0.45);
        root.add(split, BorderLayout.CENTER);

        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btnSave.setEnabled(false);
        btnSave.setToolTipText("Applica in memoria il testo incastrato senza salvare su disco (usa Elabora/Salva per salvare il file)");
        bottom.add(btnSave);
        bottom.add(btnClose);
        root.add(bottom, BorderLayout.SOUTH);

        setContentPane(root);
    }

    private void wireActions() {
        btnLoadTxt.addActionListener(e -> loadTextFile());
        chkAllowNear.addActionListener(e -> recomputeFit());
        btnRefit.addActionListener(e -> recomputeFit());
        btnSave.addActionListener(e -> saveFittedMidi());
        btnClose.addActionListener(e -> dispose());

        inputArea.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                lastEditOffset = e.getOffset() + e.getLength();
                recomputeTimer.restart();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                lastEditOffset = e.getOffset();
                recomputeTimer.restart();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                lastEditOffset = e.getOffset();
                recomputeTimer.restart();
            }
        });
    }

    private void showInitialMaskPreview() {
        // Run with empty text only to count total '?' slots
        MidiFixer.WordBoxFitResult r = MidiFixer.fitTextIntoWordBox(originalMidiBytes, "", new MidiFixer.WordBoxFitOptions());
        if (r.totalSlots > 0) {
            statsLabel.setText("Trovate " + r.totalSlots
                    + " parole '?' WORDBOX nel MIDI. Carica un file .txt o incolla il testo a sinistra.");
        } else {
            statsLabel.setText(r.error != null ? r.error : "Nessuna parola '?' WORDBOX trovata.");
        }
    }

    private void loadTextFile() {
        JFileChooser fc = new JFileChooser(MidiNewlineFixer.getSavedTextDirectory(lastDirectory));
        fc.setDialogTitle("Carica testo canzone (.txt)");
        fc.setFileFilter(new FileNameExtensionFilter("File di testo (*.txt)", "txt"));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File file = fc.getSelectedFile();
        if (file == null) {
            return;
        }
        lastDirectory = file.getParentFile();
        MidiNewlineFixer.saveTextDirectory(lastDirectory);
        try {
            byte[] raw = Files.readAllBytes(file.toPath());
            String text = decodeTextBytes(raw);
            inputArea.setText(text);
            inputArea.setCaretPosition(0);
            lastEditOffset = 0;
            recomputeFit();
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this,
                    "Errore lettura file di testo: " + ex.getMessage(),
                    "Errore", JOptionPane.ERROR_MESSAGE);
        }
    }

    private static String decodeTextBytes(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return "";
        }
        int offset = 0;
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw, offset, raw.length - offset))
                    .toString();
        } catch (CharacterCodingException ex) {
            return new String(raw, offset, raw.length - offset, Charset.forName("Windows-1252"));
        }
    }

    private void recomputeFit() {
        recomputeTimer.stop();
        String text = inputArea.getText();
        if (text == null || text.trim().isEmpty()) {
            lastResult = null;
            setPreviewTextWithQuestionHighlight("", 0);
            btnSave.setEnabled(false);
            showInitialMaskPreview();
            return;
        }
        MidiFixer.WordBoxFitOptions opts = new MidiFixer.WordBoxFitOptions();
        opts.allowNearLength = chkAllowNear.isSelected();
        MidiFixer.WordBoxFitResult res = MidiFixer.fitTextIntoWordBox(originalMidiBytes, text, opts);
        lastResult = res;
        if (!res.ok) {
            setPreviewTextWithQuestionHighlight("", 0);
            btnSave.setEnabled(false);
            statsLabel.setText("Errore: " + res.error);
            return;
        }
        int editPos = (lastEditOffset >= 0) ? lastEditOffset : inputArea.getCaretPosition();
        int targetOffset = res.findPreviewOffsetForInputOffset(editPos);
        setPreviewTextWithQuestionHighlight(res.previewText, targetOffset);
        btnSave.setEnabled(res.matchedSlots > 0);
        statsLabel.setText("Slot '?': " + res.totalSlots
                + " | Incastrate: " + res.matchedSlots
                + " (" + res.exactMatches + " esatte, " + res.nearMatches + " simili)"
                + " | Rimaste '?': " + res.unmatchedSlots);
    }

    private void setPreviewTextWithQuestionHighlight(String text, int targetOffset) {
        StyledDocument doc = previewArea.getStyledDocument();
        try {
            doc.remove(0, doc.getLength());
            if (text != null && !text.isEmpty()) {
                int n = text.length();
                int i = 0;
                while (i < n) {
                    boolean isQ = text.charAt(i) == '?';
                    int start = i;
                    while (i < n && (text.charAt(i) == '?') == isQ) {
                        i++;
                    }
                    doc.insertString(doc.getLength(), text.substring(start, i),
                            isQ ? STYLE_QUESTION_MARK : STYLE_NORMAL);
                }
            }
        } catch (BadLocationException ignored) {
            previewArea.setText(text != null ? text : "");
        }
        int clamped = Math.max(0, Math.min(targetOffset, doc.getLength()));
        previewArea.setCaretPosition(clamped);
        SwingUtilities.invokeLater(() -> scrollPreviewToOffset(clamped));
    }

    @SuppressWarnings("deprecation")
    private void scrollPreviewToOffset(int offset) {
        if (rightScroll == null) {
            return;
        }
        int docLen = previewArea.getDocument().getLength();
        int clamped = Math.max(0, Math.min(offset, docLen));
        try {
            Rectangle r = previewArea.modelToView(clamped);
            if (r == null) {
                return;
            }
            JViewport vp = rightScroll.getViewport();
            int viewHeight = vp.getExtentSize().height;
            int contentHeight = previewArea.getPreferredSize().height;
            int targetY = Math.max(0, r.y - viewHeight / 3);
            int maxY = Math.max(0, contentHeight - viewHeight);
            if (targetY > maxY) {
                targetY = maxY;
            }
            vp.setViewPosition(new Point(0, targetY));
        } catch (BadLocationException ignored) {
            // ignore out-of-range during rapid edits
        }
    }

    private void saveFittedMidi() {
        if (lastResult == null || !lastResult.ok || lastResult.outputBytes == null || lastResult.matchedSlots == 0) {
            return;
        }
        if (saveCallback != null && saveCallback.onSave(lastResult.outputBytes)) {
            dispose();
        }
    }
}
