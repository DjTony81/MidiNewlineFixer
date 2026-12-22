import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.JTextPane;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.border.TitledBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.AbstractDocument;
import javax.swing.text.AttributeSet;
import javax.swing.text.BadLocationException;
import javax.swing.text.DocumentFilter;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;

/**
 * Pannello di anteprima affiancata (Prima vs Dopo) integrato nel form principale.
 * Il pannello "Dopo" e' modificabile e colora in rosso la prima lettera di ogni
 * evento Lyric/Text per renderne visibili i confini durante l'editing.
 */
public class TextPreviewPanel extends JPanel {

    public interface SaveHandler {
        boolean onSaveEditedMidi(Path file, byte[] editedMidiBytes);
    }

    public interface StagedUndoHandler {
        boolean canUndoStaged(Path file);
        boolean onUndoStaged(Path file);
    }

    private static final String PLACEHOLDER = "Seleziona un file nella tabella dei risultati (o scegli un singolo file) per vedere l'anteprima del testo.";

    private final JLabel infoLabel = new JLabel(PLACEHOLDER);
    private final JCheckBox chkShowChords = new JCheckBox("Mostra accordi", false);
    private final JCheckBox chkMarkers = new JCheckBox("Mostra [0D]/[0A]", false);
    private final JCheckBox chkWrap = new JCheckBox("A capo automatico", false);
    private final JButton btnWordBoxFit = new JButton("Incastra testo WORDBOX...");
    private final JButton btnNoteEditor = new JButton("Editor sillabe / note...");
    private final JButton btnChordEditor = new JButton("Editor accordi...");
    private final JButton btnMidiEditor = new JButton("Editor MIDI...");
    private final JButton btnUndo = new JButton("Undo");
    private final JButton btnSaveEdits = new JButton("Applica");

    private final JTextArea beforeArea = new JTextArea();
    private final JTextPane afterPane;
    private final TitledBorder beforeBorder = BorderFactory.createTitledBorder("Prima (originale)");
    private final TitledBorder afterBorder = BorderFactory.createTitledBorder("Dopo (corretto - modificabile)");
    private final JScrollPane leftScroll;
    private final JScrollPane rightScroll;

    private final SimpleAttributeSet normalAttr = new SimpleAttributeSet();
    private final SimpleAttributeSet firstLetterAttr = new SimpleAttributeSet();

    private Path currentFile;
    private MidiFixer.PreviewData currentPreview;
    private SaveHandler saveHandler;
    private StagedUndoHandler stagedUndoHandler;
    private boolean currentHasStagedEdits = false;
    private static final int MAX_UNDO_STEPS = 200;
    private final List<EventSpan> eventSpans = new ArrayList<EventSpan>();
    private final Set<Long> removedEventKeys = new LinkedHashSet<Long>();
    private final Deque<EditSnapshot> undoStack = new ArrayDeque<EditSnapshot>();
    private boolean updatingDocument = false;
    private boolean highlightPending = false;
    private boolean dirty = false;
    private int lastRemovedOffset = -1;
    private int lastRemovedSpan = -1;

    private static final class EditSnapshot {
        final String text;
        final List<EventSpan> spans;
        final Set<Long> removedKeys;
        final int caretPosition;

        EditSnapshot(String text, List<EventSpan> spans, Set<Long> removedKeys, int caretPosition) {
            this.text = text;
            this.spans = spans;
            this.removedKeys = removedKeys;
            this.caretPosition = caretPosition;
        }
    }

    private static final class EventSpan {
        final MidiFixer.PreviewEvent event; // null for newly inserted (split) events
        final String originalText;
        final int trackIndex;
        final long tick;
        final int metaType;
        final int anchorEventIndex;
        final boolean isInserted;
        int start;
        int end;

        EventSpan(MidiFixer.PreviewEvent event, String originalText, int start, int end) {
            this.event = event;
            this.originalText = originalText;
            this.trackIndex = event.trackIndex;
            this.tick = event.tick;
            this.metaType = event.metaType;
            this.anchorEventIndex = event.eventIndex;
            this.isInserted = false;
            this.start = start;
            this.end = end;
        }

        private EventSpan(int trackIndex, long tick, int metaType, int anchorEventIndex, int start, int end) {
            this.event = null;
            this.originalText = null;
            this.trackIndex = trackIndex;
            this.tick = tick;
            this.metaType = metaType;
            this.anchorEventIndex = anchorEventIndex;
            this.isInserted = true;
            this.start = start;
            this.end = end;
        }

        static EventSpan inserted(int trackIndex, long tick, int metaType, int anchorEventIndex, int start, int end) {
            return new EventSpan(trackIndex, tick, metaType, anchorEventIndex, start, end);
        }

        EventSpan copy() {
            if (isInserted) {
                return new EventSpan(trackIndex, tick, metaType, anchorEventIndex, start, end);
            }
            return new EventSpan(event, originalText, start, end);
        }
    }

    public TextPreviewPanel() {
        super(new BorderLayout(6, 6));
        setBorder(BorderFactory.createTitledBorder("Anteprima testo"));

        Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 13);
        StyleConstants.setFontFamily(normalAttr, Font.MONOSPACED);
        StyleConstants.setFontSize(normalAttr, 13);
        StyleConstants.setForeground(normalAttr, new Color(25, 25, 25));
        StyleConstants.setBold(normalAttr, false);

        StyleConstants.setFontFamily(firstLetterAttr, Font.MONOSPACED);
        StyleConstants.setFontSize(firstLetterAttr, 13);
        StyleConstants.setForeground(firstLetterAttr, new Color(205, 0, 0));
        StyleConstants.setBold(firstLetterAttr, true);

        beforeArea.setEditable(false);
        beforeArea.setFont(mono);
        beforeArea.setMargin(new Insets(5, 7, 5, 7));
        beforeArea.setBackground(Color.WHITE);
        beforeArea.setForeground(new Color(25, 25, 25));
        beforeArea.setToolTipText("Testo visualizzato prima della correzione (ogni 0D e ogni 0A va a capo)");

        afterPane = new JTextPane() {
            @Override
            public boolean getScrollableTracksViewportWidth() {
                return chkWrap.isSelected() || super.getScrollableTracksViewportWidth();
            }
        };
        afterPane.setFont(mono);
        afterPane.setMargin(new Insets(5, 7, 5, 7));
        afterPane.setBackground(Color.WHITE);
        afterPane.setForeground(new Color(25, 25, 25));
        afterPane.setToolTipText("Testo corretto modificabile (prima lettera di ogni evento in rosso; Ctrl+Invio: dividi/unisci sillaba; Alt+Sinistra/Destra: sposta inizio sillaba)");
        installSyllableShortcuts();

        ((AbstractDocument) afterPane.getStyledDocument()).setDocumentFilter(new DocumentFilter() {
            @Override
            public void insertString(FilterBypass fb, int offset, String text, AttributeSet attr)
                    throws BadLocationException {
                if (!updatingDocument && text != null && !text.isEmpty()) {
                    pushUndoSnapshot(fb.getDocument());
                }
                int beforeLen = fb.getDocument().getLength();
                super.insertString(fb, offset, text, attr);
                int actualInsLen = fb.getDocument().getLength() - beforeLen;
                if (!updatingDocument && actualInsLen > 0) {
                    int hint = (offset == lastRemovedOffset) ? lastRemovedSpan : -1;
                    lastRemovedOffset = -1;
                    lastRemovedSpan = -1;
                    adjustSpansForInsert(offset, actualInsLen, hint);
                }
            }

            @Override
            public void remove(FilterBypass fb, int offset, int length) throws BadLocationException {
                if (!updatingDocument && length > 0) {
                    pushUndoSnapshot(fb.getDocument());
                }
                int removedSpan = (!updatingDocument && length > 0) ? findSpanForReplace(offset) : -1;
                int beforeLen = fb.getDocument().getLength();
                super.remove(fb, offset, length);
                int actualRemLen = beforeLen - fb.getDocument().getLength();
                if (!updatingDocument && actualRemLen > 0) {
                    adjustSpansForRemove(offset, actualRemLen);
                    lastRemovedOffset = offset;
                    lastRemovedSpan = removedSpan;
                }
            }

            @Override
            public void replace(FilterBypass fb, int offset, int length, String text, AttributeSet attrs)
                    throws BadLocationException {
                boolean hasChange = (length > 0) || (text != null && !text.isEmpty());
                if (!updatingDocument && hasChange) {
                    pushUndoSnapshot(fb.getDocument());
                }
                int targetIdx = (!updatingDocument && length > 0) ? findSpanForReplace(offset) : -1;
                int beforeLen = fb.getDocument().getLength();
                super.replace(fb, offset, length, text, attrs);
                int afterLen = fb.getDocument().getLength();
                if (!updatingDocument) {
                    if (length > 0) {
                        adjustSpansForRemove(offset, length);
                    }
                    int actualInsLen = afterLen - (beforeLen - length);
                    if (actualInsLen > 0) {
                        int hint = (targetIdx >= 0) ? targetIdx
                                : (offset == lastRemovedOffset ? lastRemovedSpan : -1);
                        lastRemovedOffset = -1;
                        lastRemovedSpan = -1;
                        adjustSpansForInsert(offset, actualInsLen, hint);
                    } else if (length > 0) {
                        lastRemovedOffset = offset;
                        lastRemovedSpan = targetIdx;
                    }
                }
            }
        });

        afterPane.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                onAfterEdited();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                onAfterEdited();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                // Ignore attribute-only updates
            }
        });

        leftScroll = new JScrollPane(beforeArea);
        leftScroll.setBorder(beforeBorder);

        rightScroll = new JScrollPane(afterPane);
        rightScroll.setBorder(afterBorder);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftScroll, rightScroll);
        split.setResizeWeight(0.5);
        split.setContinuousLayout(true);

        JPanel topBar = new JPanel(new BorderLayout(8, 0));
        infoLabel.setForeground(new Color(80, 80, 80));
        topBar.add(infoLabel, BorderLayout.CENTER);

        JPanel controls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        chkShowChords.setToolTipText("Mostra o nasconde gli eventi accordi (nascosti di default)");
        chkMarkers.setToolTipText("Mostra [0D] e [0A] prima di ogni ritorno a capo (sola lettura)");
        chkWrap.setToolTipText("Attiva o disattiva l'andata a capo automatica per le righe lunghe");
        btnWordBoxFit.setToolTipText("Carica un testo .txt e incastralo nelle parole '?' del formato WORDBOX in base alla lunghezza");
        btnWordBoxFit.setEnabled(false);
        btnNoteEditor.setToolTipText("Apre l'editor avanzato con piano roll per agganciare le sillabe alle note MIDI");
        btnNoteEditor.setEnabled(false);
        btnChordEditor.setToolTipText("Apre l'editor accordi con timeline a misure/beat, griglia snap 1/1..1/16, NoChords e import/export | ... |");
        btnChordEditor.setEnabled(false);
        btnMidiEditor.setToolTipText("Apre l'editor MIDI generico (Mixer canali/strumenti GM, Tempo BPM, Accordi e Lista eventi MIDI)");
        btnMidiEditor.setEnabled(false);
        btnUndo.setToolTipText("Annulla l'ultima modifica fino al salvataggio su disco con Elabora/Salva (Ctrl+Z)");
        btnUndo.setEnabled(false);
        btnSaveEdits.setToolTipText("Applica in memoria le modifiche del pannello Dopo senza salvare su disco (usa Elabora/Salva per salvare il file)");
        btnSaveEdits.setEnabled(false);

        chkShowChords.addActionListener(e -> refreshText());
        chkMarkers.addActionListener(e -> refreshText());
        chkWrap.addActionListener(e -> {
            boolean wrap = chkWrap.isSelected();
            beforeArea.setLineWrap(wrap);
            beforeArea.setWrapStyleWord(wrap);
            afterPane.revalidate();
            rightScroll.revalidate();
        });
        btnWordBoxFit.addActionListener(e -> openWordBoxFitDialog());
        btnNoteEditor.addActionListener(e -> openNoteEditor());
        btnChordEditor.addActionListener(e -> openChordEditor());
        btnMidiEditor.addActionListener(e -> openGenericMidiEditor());
        btnUndo.addActionListener(e -> undo());
        btnSaveEdits.addActionListener(e -> triggerSave());

        controls.add(chkShowChords);
        controls.add(chkMarkers);
        controls.add(chkWrap);
        controls.add(btnWordBoxFit);
        controls.add(btnNoteEditor);
        controls.add(btnChordEditor);
        controls.add(btnMidiEditor);
        controls.add(btnUndo);
        controls.add(btnSaveEdits);
        topBar.add(controls, BorderLayout.EAST);

        JLabel shortcutHint = new JLabel(
                "Scorciatoie pannello Dopo: Ctrl+Z = Undo | Ctrl+Invio = dividi/unisci inizio sillaba | Alt+\u2190 / Alt+\u2192 = sposta confine sillaba");
        shortcutHint.setForeground(new Color(95, 95, 95));
        shortcutHint.setFont(shortcutHint.getFont().deriveFont(Font.PLAIN, 11f));

        add(topBar, BorderLayout.NORTH);
        add(split, BorderLayout.CENTER);
        add(shortcutHint, BorderLayout.SOUTH);
    }

    private void installSyllableShortcuts() {
        javax.swing.InputMap im = afterPane.getInputMap(JComponent.WHEN_FOCUSED);
        javax.swing.ActionMap am = afterPane.getActionMap();

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK), "toggleSyllableBoundary");
        am.put("toggleSyllableBoundary", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                toggleSyllableBoundary();
            }
        });

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, InputEvent.ALT_DOWN_MASK), "shiftSyllableLeft");
        am.put("shiftSyllableLeft", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                shiftSyllableBoundary(-1);
            }
        });

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, InputEvent.ALT_DOWN_MASK), "shiftSyllableRight");
        am.put("shiftSyllableRight", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                shiftSyllableBoundary(1);
            }
        });

        int menuMask = InputEvent.CTRL_DOWN_MASK;
        try {
            menuMask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMask();
        } catch (java.awt.HeadlessException ignored) {
            menuMask = InputEvent.CTRL_DOWN_MASK;
        }
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, menuMask), "undoPreviewEdit");
        am.put("undoPreviewEdit", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                undo();
            }
        });
    }

    public boolean canUndo() {
        return !undoStack.isEmpty() || canUndoStagedCurrent();
    }

    private boolean canUndoStagedCurrent() {
        return stagedUndoHandler != null && currentFile != null && stagedUndoHandler.canUndoStaged(currentFile);
    }

    public void setStagedUndoHandler(StagedUndoHandler handler) {
        this.stagedUndoHandler = handler;
    }

    private void pushUndoSnapshot(javax.swing.text.Document doc) {
        if (doc == null || currentPreview == null) {
            return;
        }
        String text;
        try {
            text = doc.getText(0, doc.getLength());
        } catch (BadLocationException e) {
            return;
        }
        List<EventSpan> spansCopy = new ArrayList<EventSpan>(eventSpans.size());
        for (EventSpan sp : eventSpans) {
            spansCopy.add(sp.copy());
        }
        Set<Long> removedCopy = new LinkedHashSet<Long>(removedEventKeys);
        int caret = Math.max(0, Math.min(afterPane.getCaretPosition(), text.length()));
        undoStack.push(new EditSnapshot(text, spansCopy, removedCopy, caret));
        while (undoStack.size() > MAX_UNDO_STEPS) {
            undoStack.removeLast();
        }
    }

    public boolean undo() {
        if (currentPreview == null) {
            return false;
        }
        if (undoStack.isEmpty()) {
            if (canUndoStagedCurrent()) {
                return stagedUndoHandler.onUndoStaged(currentFile);
            }
            return false;
        }
        EditSnapshot snap = undoStack.pop();
        updatingDocument = true;
        try {
            StyledDocument doc = afterPane.getStyledDocument();
            doc.remove(0, doc.getLength());
            if (!snap.text.isEmpty()) {
                doc.insertString(0, snap.text, normalAttr);
            }
            eventSpans.clear();
            for (EventSpan sp : snap.spans) {
                eventSpans.add(sp.copy());
            }
            removedEventKeys.clear();
            removedEventKeys.addAll(snap.removedKeys);
            lastRemovedOffset = -1;
            lastRemovedSpan = -1;
            applyFirstLetterHighlights();
            int caret = Math.max(0, Math.min(snap.caretPosition, doc.getLength()));
            afterPane.setCaretPosition(caret);
        } catch (BadLocationException ignored) {
        } finally {
            updatingDocument = false;
        }
        boolean stillDirty = !undoStack.isEmpty();
        dirty = stillDirty;
        btnUndo.setEnabled(stillDirty || canUndoStagedCurrent());
        btnSaveEdits.setEnabled(stillDirty && saveHandler != null && !eventSpans.isEmpty());
        chkMarkers.setEnabled(!stillDirty);
        chkShowChords.setEnabled(!stillDirty);
        int lines = MidiFixer.countLines(afterPane.getText());
        if (stillDirty) {
            afterBorder.setTitle("Dopo (modificato * - " + lines + " righe)");
        } else if (currentHasStagedEdits) {
            afterBorder.setTitle("Dopo (modifiche applicate — clicca Elabora/Salva per salvare - " + lines + " righe)");
        } else {
            afterBorder.setTitle("Dopo (corretto - modificabile - " + lines + " righe)");
        }
        rightScroll.repaint();
        return true;
    }

    public void setSaveHandler(SaveHandler handler) {
        this.saveHandler = handler;
    }

    public boolean hasUnsavedEdits() {
        return dirty;
    }

    public void setEditingLocked(boolean locked) {
        if (locked) {
            afterPane.setEditable(false);
            btnUndo.setEnabled(false);
            btnSaveEdits.setEnabled(false);
            btnNoteEditor.setEnabled(false);
            btnChordEditor.setEnabled(false);
            btnMidiEditor.setEnabled(false);
            btnWordBoxFit.setEnabled(false);
        } else {
            boolean hasPreview = (currentPreview != null);
            afterPane.setEditable(hasPreview && !chkMarkers.isSelected() && !eventSpans.isEmpty());
            btnUndo.setEnabled(hasPreview && canUndo());
            btnSaveEdits.setEnabled(hasPreview && dirty && saveHandler != null && !eventSpans.isEmpty());
            btnNoteEditor.setEnabled(hasPreview && currentPreview.baseAfterBytes != null);
            btnChordEditor.setEnabled(hasPreview && currentPreview.baseAfterBytes != null);
            btnMidiEditor.setEnabled(hasPreview && currentPreview.baseAfterBytes != null);
            btnWordBoxFit.setEnabled(hasPreview && currentPreview.wordBoxOnlyQuestionMarks);
        }
    }

    public void clearPreview() {
        currentFile = null;
        currentPreview = null;
        currentHasStagedEdits = false;
        eventSpans.clear();
        removedEventKeys.clear();
        undoStack.clear();
        dirty = false;
        btnWordBoxFit.setEnabled(false);
        btnNoteEditor.setEnabled(false);
        btnChordEditor.setEnabled(false);
        btnMidiEditor.setEnabled(false);
        btnUndo.setEnabled(false);
        btnSaveEdits.setEnabled(false);
        chkMarkers.setEnabled(true);
        chkShowChords.setEnabled(true);
        infoLabel.setText(PLACEHOLDER);
        infoLabel.setToolTipText(null);
        infoLabel.setForeground(new Color(80, 80, 80));
        beforeBorder.setTitle("Prima (originale)");
        afterBorder.setTitle("Dopo (corretto - modificabile)");
        leftScroll.repaint();
        rightScroll.repaint();
        updatingDocument = true;
        try {
            beforeArea.setText("");
            afterPane.setText("");
            afterPane.setEditable(false);
        } finally {
            updatingDocument = false;
        }
    }

    public void showError(Path file, String message) {
        currentFile = file;
        currentPreview = null;
        currentHasStagedEdits = false;
        eventSpans.clear();
        removedEventKeys.clear();
        undoStack.clear();
        dirty = false;
        btnWordBoxFit.setEnabled(false);
        btnNoteEditor.setEnabled(false);
        btnChordEditor.setEnabled(false);
        btnMidiEditor.setEnabled(false);
        btnUndo.setEnabled(false);
        btnSaveEdits.setEnabled(false);
        chkMarkers.setEnabled(true);
        chkShowChords.setEnabled(true);
        String name = (file != null && file.getFileName() != null) ? file.getFileName().toString() : "";
        infoLabel.setText((name.isEmpty() ? "" : name + " — ") + message);
        infoLabel.setToolTipText(file != null ? file.toAbsolutePath().toString() : null);
        infoLabel.setForeground(new Color(190, 0, 0));
        beforeBorder.setTitle("Prima (originale)");
        afterBorder.setTitle("Dopo (corretto - modificabile)");
        leftScroll.repaint();
        rightScroll.repaint();
        updatingDocument = true;
        try {
            beforeArea.setText("");
            afterPane.setText("");
            afterPane.setEditable(false);
        } finally {
            updatingDocument = false;
        }
    }

    public void showPreview(Path file, MidiFixer.PreviewData data) {
        showPreview(file, data, false);
    }

    public void showPreview(Path file, MidiFixer.PreviewData data, boolean hasStagedEdits) {
        this.currentFile = file;
        this.currentPreview = data;
        this.currentHasStagedEdits = hasStagedEdits;
        this.dirty = false;
        boolean hasWbQ = false;
        if (data != null && data.wordBoxOnlyQuestionMarks) {
            hasWbQ = true;
        } else if (file != null) {
            try {
                hasWbQ = MidiFixer.hasQuestionMarkWordBox(Files.readAllBytes(file));
            } catch (IOException ignored) {
                hasWbQ = false;
            }
        }
        btnWordBoxFit.setEnabled(hasWbQ);
        btnNoteEditor.setEnabled(data != null && data.baseAfterBytes != null);
        btnChordEditor.setEnabled(data != null && data.baseAfterBytes != null);
        btnMidiEditor.setEnabled(data != null && data.baseAfterBytes != null);
        undoStack.clear();
        btnUndo.setEnabled(canUndoStagedCurrent());
        btnSaveEdits.setEnabled(false);
        chkMarkers.setEnabled(true);
        chkShowChords.setEnabled(true);
        refreshText();
    }

    private void openWordBoxFitDialog() {
        if (currentFile == null) {
            return;
        }
        byte[] rawBytes;
        if (currentHasStagedEdits && currentPreview != null && currentPreview.baseAfterBytes != null) {
            rawBytes = currentPreview.baseAfterBytes;
        } else {
            try {
                rawBytes = Files.readAllBytes(currentFile);
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(this,
                        "Errore lettura MIDI: " + ex.getMessage(),
                        "Incastra testo WORDBOX", JOptionPane.ERROR_MESSAGE);
                return;
            }
        }
        String name = (currentFile.getFileName() != null) ? currentFile.getFileName().toString() : "MIDI";
        java.awt.Window owner = SwingUtilities.getWindowAncestor(this);
        WordBoxFitDialog dlg = new WordBoxFitDialog(
                owner,
                name,
                rawBytes,
                new WordBoxFitDialog.SaveCallback() {
                    @Override
                    public boolean onSave(byte[] updatedMidiBytes) {
                        if (saveHandler != null && currentFile != null) {
                            return saveHandler.onSaveEditedMidi(currentFile, updatedMidiBytes);
                        }
                        return false;
                    }
                });
        dlg.setVisible(true);
    }

    private void openChordEditor() {
        if (currentPreview == null || currentPreview.baseAfterBytes == null || currentFile == null) {
            return;
        }
        if (dirty) {
            int choice = JOptionPane.showConfirmDialog(
                    this,
                    "Ci sono modifiche di testo non applicate nel pannello Dopo.\n"
                            + "Applicando dall'Editor Accordi queste modifiche andranno perse.\n"
                            + "Vuoi aprire comunque l'Editor Accordi sull'ultima versione applicata?",
                    "Editor Accordi",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            if (choice != JOptionPane.YES_OPTION) {
                return;
            }
        }
        String name = (currentFile.getFileName() != null) ? currentFile.getFileName().toString() : "MIDI";
        java.awt.Window owner = SwingUtilities.getWindowAncestor(this);
        ChordEditorDialog dlg = new ChordEditorDialog(
                owner,
                name,
                currentPreview.baseAfterBytes,
                new ChordEditorDialog.SaveCallback() {
                    @Override
                    public boolean onSave(byte[] updatedMidiBytes) {
                        if (saveHandler != null && currentFile != null) {
                            return saveHandler.onSaveEditedMidi(currentFile, updatedMidiBytes);
                        }
                        return false;
                    }
                });
        dlg.setVisible(true);
    }

    private void openGenericMidiEditor() {
        if (currentPreview == null || currentPreview.baseAfterBytes == null || currentFile == null) {
            return;
        }
        if (dirty) {
            int choice = JOptionPane.showConfirmDialog(
                    this,
                    "Ci sono modifiche di testo non applicate nel pannello Dopo.\n"
                            + "Applicando dall'Editor MIDI queste modifiche andranno perse.\n"
                            + "Vuoi aprire comunque l'Editor MIDI sull'ultima versione applicata?",
                    "Editor MIDI",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            if (choice != JOptionPane.YES_OPTION) {
                return;
            }
        }
        String name = (currentFile.getFileName() != null) ? currentFile.getFileName().toString() : "MIDI";
        java.awt.Window owner = SwingUtilities.getWindowAncestor(this);
        GenericMidiEditorDialog dlg = new GenericMidiEditorDialog(
                owner,
                name,
                currentPreview.baseAfterBytes,
                new GenericMidiEditorDialog.SaveCallback() {
                    @Override
                    public boolean onSave(byte[] updatedMidiBytes) {
                        if (saveHandler != null && currentFile != null) {
                            return saveHandler.onSaveEditedMidi(currentFile, updatedMidiBytes);
                        }
                        return false;
                    }
                });
        dlg.setVisible(true);
    }

    private void openNoteEditor() {
        if (currentPreview == null || currentPreview.baseAfterBytes == null || currentFile == null) {
            return;
        }
        if (dirty) {
            int choice = JOptionPane.showConfirmDialog(
                    this,
                    "Ci sono modifiche di testo non applicate nel pannello Dopo.\n"
                            + "Applicando dall'editor sillabe/note queste modifiche andranno perse.\n"
                            + "Vuoi aprire comunque l'editor sull'ultima versione applicata?",
                    "Editor sillabe / note",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            if (choice != JOptionPane.YES_OPTION) {
                return;
            }
        }
        String name = (currentFile.getFileName() != null) ? currentFile.getFileName().toString() : "MIDI";
        java.awt.Window owner = SwingUtilities.getWindowAncestor(this);
        SyllableNoteEditorDialog dlg = new SyllableNoteEditorDialog(
                owner,
                name,
                currentPreview.baseAfterBytes,
                new MidiFixer.Options(),
                new SyllableNoteEditorDialog.SaveCallback() {
                    @Override
                    public boolean onSave(byte[] updatedMidiBytes) {
                        if (saveHandler != null && currentFile != null) {
                            return saveHandler.onSaveEditedMidi(currentFile, updatedMidiBytes);
                        }
                        return false;
                    }
                });
        dlg.setVisible(true);
    }

    private void refreshText() {
        if (currentPreview == null) {
            return;
        }
        boolean markers = chkMarkers.isSelected();
        boolean showChords = chkShowChords.isSelected();

        String beforeStr = MidiFixer.renderPreviewEvents(currentPreview.beforeEvents, markers, showChords);
        String afterPlain = MidiFixer.renderPreviewEvents(currentPreview.afterEvents, false, showChords);
        int bLines = MidiFixer.countLines(MidiFixer.renderPreviewEvents(currentPreview.beforeEvents, false, showChords));
        int aLines = MidiFixer.countLines(afterPlain);

        String fileName = (currentFile != null && currentFile.getFileName() != null)
                ? currentFile.getFileName().toString() : "";
        String chordNote = (!showChords && currentPreview.hiddenChordCount > 0)
                ? " | Accordi nascosti: " + currentPreview.hiddenChordCount : "";
        String srcNote = "";
        if (currentPreview.detectedSource == MidiFixer.InputLyricSource.WORDBOX) {
            srcNote = " | Sorgente: WORDBOX / MidiSoft";
        } else if (currentPreview.detectedSource == MidiFixer.InputLyricSource.TUNE1000) {
            srcNote = " | Sorgente: Tune1000 (FF 05)";
        } else if (currentPreview.detectedSource == MidiFixer.InputLyricSource.SOFT_KARAOKE) {
            srcNote = " | Sorgente: Soft Karaoke (.kar)";
        } else if (currentPreview.detectedSource == MidiFixer.InputLyricSource.SOLTON) {
            srcNote = " | Sorgente: Solton / Ketron";
        } else if (currentPreview.detectedSource == MidiFixer.InputLyricSource.GENERALMUSIC_WX) {
            srcNote = " | Sorgente: Generalmusic WX";
        } else if (currentPreview.detectedSource == MidiFixer.InputLyricSource.YAMAHA_XF) {
            srcNote = " | Sorgente: Yamaha XF";
        } else if (currentPreview.detectedSource == MidiFixer.InputLyricSource.LYRIC) {
            srcNote = " | Sorgente: Lyrics (FF 05)";
        } else if (currentPreview.detectedSource == MidiFixer.InputLyricSource.TEXT) {
            srcNote = " | Sorgente: Text (FF 01)";
        }

        String summary;
        if (currentPreview.eventCount == 0) {
            if (currentPreview.wordBoxOnlyQuestionMarks) {
                summary = fileName + " — WORDBOX ignorato (solo '?') — nessun altro testo karaoke trovato";
            } else {
                summary = fileName + " — Nessun testo karaoke con i filtri attuali";
            }
            infoLabel.setForeground(new Color(80, 80, 80));
        } else if (currentPreview.fixResult.modified()) {
            summary = fileName + " — Correzioni: " + currentPreview.fixResult.totalFixes()
                    + " (" + CommandLine.formatDetails(currentPreview.fixResult) + ")"
                    + " | Righe: " + bLines + " -> " + aLines + srcNote + chordNote;
            infoLabel.setForeground(new Color(0, 115, 0));
        } else if (currentPreview.fixResult.unsyncedSingleText) {
            summary = fileName + " — Solo 1 riga di testo non sincronizzata (ignorato) | Righe: " + bLines + srcNote + chordNote;
            infoLabel.setForeground(new Color(80, 80, 80));
        } else {
            summary = fileName + " — Nessuna correzione necessaria | Righe: " + bLines + srcNote + chordNote;
            infoLabel.setForeground(new Color(80, 80, 80));
        }
        infoLabel.setText(summary);
        infoLabel.setToolTipText(currentFile != null ? currentFile.toAbsolutePath().toString() : null);

        beforeBorder.setTitle("Prima (originale - " + bLines + " righe)");
        if (markers) {
            afterBorder.setTitle("Dopo (sola lettura con marcatori - " + aLines + " righe)");
        } else if (currentHasStagedEdits) {
            afterBorder.setTitle("Dopo (modifiche applicate — clicca Elabora/Salva per salvare - " + aLines + " righe)");
        } else {
            afterBorder.setTitle("Dopo (corretto - modificabile - " + aLines + " righe)");
        }
        leftScroll.repaint();
        rightScroll.repaint();

        updatingDocument = true;
        try {
            eventSpans.clear();
            removedEventKeys.clear();
            undoStack.clear();
            lastRemovedOffset = -1;
            lastRemovedSpan = -1;
            StyledDocument doc = afterPane.getStyledDocument();
            doc.remove(0, doc.getLength());

            if (currentPreview.eventCount == 0) {
                String empty = "(Nessun testo Lyric/Text presente)";
                beforeArea.setText(empty);
                doc.insertString(0, empty, normalAttr);
                afterPane.setEditable(false);
            } else {
                beforeArea.setText(beforeStr);
                for (MidiFixer.PreviewEvent ev : currentPreview.afterEvents) {
                    if (!showChords && ev.chord) {
                        continue;
                    }
                    String seg = MidiFixer.renderEventPayload(ev.payload, markers);
                    int start = doc.getLength();
                    if (!seg.isEmpty()) {
                        doc.insertString(start, seg, normalAttr);
                    }
                    int end = doc.getLength();
                    eventSpans.add(new EventSpan(ev, seg, start, end));
                }
                applyFirstLetterHighlights();
                afterPane.setEditable(!markers && !eventSpans.isEmpty());
            }
            beforeArea.setCaretPosition(0);
            afterPane.setCaretPosition(0);
        } catch (BadLocationException ignored) {
        } finally {
            updatingDocument = false;
            dirty = false;
            btnUndo.setEnabled(canUndoStagedCurrent());
            btnSaveEdits.setEnabled(false);
        }
    }

    private void onAfterEdited() {
        if (updatingDocument || currentPreview == null) {
            return;
        }
        dirty = true;
        btnUndo.setEnabled(canUndo());
        btnSaveEdits.setEnabled(saveHandler != null && !eventSpans.isEmpty());
        chkMarkers.setEnabled(false);
        chkShowChords.setEnabled(false);

        if (!highlightPending) {
            highlightPending = true;
            SwingUtilities.invokeLater(() -> {
                highlightPending = false;
                if (currentPreview == null) {
                    return;
                }
                updatingDocument = true;
                try {
                    applyFirstLetterHighlights();
                    int lines = MidiFixer.countLines(afterPane.getText());
                    afterBorder.setTitle("Dopo (modificato * - " + lines + " righe)");
                    rightScroll.repaint();
                } finally {
                    updatingDocument = false;
                }
            });
        }
    }

    private void applyFirstLetterHighlights() {
        StyledDocument doc = afterPane.getStyledDocument();
        int docLen = doc.getLength();
        if (docLen == 0 || eventSpans.isEmpty()) {
            return;
        }
        doc.setCharacterAttributes(0, docLen, normalAttr, true);

        String fullText;
        try {
            fullText = doc.getText(0, docLen);
        } catch (BadLocationException e) {
            return;
        }

        int count = eventSpans.size();
        for (int i = 0; i < count; i++) {
            EventSpan span = eventSpans.get(i);
            int s = Math.max(0, Math.min(span.start, docLen));
            int e = Math.max(s, Math.min(span.end, docLen));
            if (s >= e) {
                continue;
            }
            int mark = findFirstVisibleCharIndex(fullText, s, e);
            if (mark >= 0) {
                doc.setCharacterAttributes(mark, 1, firstLetterAttr, true);
            }
        }
    }

    private int findSpanForReplace(int offset) {
        int count = eventSpans.size();
        for (int i = 0; i < count; i++) {
            EventSpan span = eventSpans.get(i);
            if (offset >= span.start && offset < span.end) {
                return i;
            }
        }
        return -1;
    }

    private static int shiftPosForRemove(int pos, int rStart, int rEnd) {
        if (pos <= rStart) {
            return pos;
        }
        if (pos >= rEnd) {
            return pos - (rEnd - rStart);
        }
        return rStart;
    }

    private void adjustSpansForRemove(int offset, int length) {
        int rStart = offset;
        int rEnd = offset + length;
        for (int i = 0; i < eventSpans.size(); i++) {
            EventSpan span = eventSpans.get(i);
            span.start = shiftPosForRemove(span.start, rStart, rEnd);
            span.end = shiftPosForRemove(span.end, rStart, rEnd);
        }
    }

    private void adjustSpansForInsert(int offset, int insLen, int explicitTarget) {
        int count = eventSpans.size();
        if (count == 0) {
            return;
        }
        int target = explicitTarget;
        if (target < 0 || target >= count) {
            if (offset <= 0) {
                target = 0;
            } else {
                target = count - 1;
                for (int i = 0; i < count; i++) {
                    EventSpan span = eventSpans.get(i);
                    if (offset > span.start && offset <= span.end) {
                        target = i;
                        break;
                    }
                    if (offset <= span.start) {
                        target = (i > 0) ? (i - 1) : 0;
                        break;
                    }
                }
            }
        }
        eventSpans.get(target).end += insLen;
        for (int i = target + 1; i < count; i++) {
            EventSpan span = eventSpans.get(i);
            span.start += insLen;
            span.end += insLen;
        }
    }

    private static int findFirstVisibleCharIndex(String text, int start, int end) {
        int firstNonNewline = -1;
        for (int idx = start; idx < end; idx++) {
            char ch = text.charAt(idx);
            if (ch == '\n' || ch == '\r') {
                continue;
            }
            if (firstNonNewline < 0) {
                firstNonNewline = idx;
            }
            if (!Character.isWhitespace(ch)) {
                return idx;
            }
        }
        return firstNonNewline;
    }

    private void toggleSyllableBoundary() {
        if (!afterPane.isEditable() || currentPreview == null || eventSpans.isEmpty()) {
            return;
        }
        StyledDocument doc = afterPane.getStyledDocument();
        int docLen = doc.getLength();
        String fullText;
        try {
            fullText = doc.getText(0, docLen);
        } catch (BadLocationException e) {
            return;
        }

        int caret = Math.max(0, Math.min(afterPane.getCaretPosition(), docLen));
        int idx = findSpanAtCaret(caret);
        if (idx < 0) {
            return;
        }

        EventSpan cur = eventSpans.get(idx);
        int firstVis = findFirstVisibleCharIndex(fullText, cur.start, cur.end);

        // Merge with previous syllable if caret is at the start (or right on the red first visible char) of event idx > 0
        if (idx > 0 && (caret == cur.start || (firstVis >= 0 && caret == firstVis))) {
            pushUndoSnapshot(doc);
            EventSpan prev = eventSpans.get(idx - 1);
            prev.end = cur.end;
            if (!cur.isInserted && cur.event != null) {
                long curKey = cur.event.key();
                boolean stillReferenced = (!prev.isInserted && prev.event != null && prev.event.key() == curKey);
                if (!stillReferenced) {
                    for (int k = 0; k < eventSpans.size(); k++) {
                        if (k == idx) continue;
                        EventSpan other = eventSpans.get(k);
                        if (!other.isInserted && other.event != null && other.event.key() == curKey) {
                            stillReferenced = true;
                            break;
                        }
                    }
                }
                if (!stillReferenced) {
                    removedEventKeys.add(Long.valueOf(curKey));
                }
            }
            eventSpans.remove(idx);
            lastRemovedOffset = -1;
            lastRemovedSpan = -1;
            onAfterEdited();
            return;
        }

        // Split current event at caret if caret splits it into two non-empty parts
        if (caret > cur.start && caret < cur.end) {
            pushUndoSnapshot(doc);
            long nextTick = cur.tick;
            for (int j = idx + 1; j < eventSpans.size(); j++) {
                EventSpan nxt = eventSpans.get(j);
                if (nxt.trackIndex == cur.trackIndex) {
                    nextTick = nxt.tick;
                    break;
                }
            }
            long midTick = (nextTick > cur.tick) ? (cur.tick + (nextTick - cur.tick) / 2L) : cur.tick;
            EventSpan right = EventSpan.inserted(
                    cur.trackIndex, midTick, cur.metaType, cur.anchorEventIndex, caret, cur.end);
            cur.end = caret;
            eventSpans.add(idx + 1, right);
            lastRemovedOffset = -1;
            lastRemovedSpan = -1;
            onAfterEdited();
        }
    }

    private void shiftSyllableBoundary(int delta) {
        if (!afterPane.isEditable() || currentPreview == null || eventSpans.size() < 2) {
            return;
        }
        int docLen = afterPane.getStyledDocument().getLength();
        int caret = Math.max(0, Math.min(afterPane.getCaretPosition(), docLen));
        int idx = findSpanAtCaret(caret);
        if (idx < 0) {
            return;
        }
        int rightIdx = (idx > 0) ? idx : 1;
        EventSpan left = eventSpans.get(rightIdx - 1);
        EventSpan right = eventSpans.get(rightIdx);

        if (delta < 0) {
            if (left.end - left.start <= 1) {
                return;
            }
            pushUndoSnapshot(afterPane.getStyledDocument());
            left.end--;
            right.start--;
        } else if (delta > 0) {
            if (right.end - right.start <= 1) {
                return;
            }
            pushUndoSnapshot(afterPane.getStyledDocument());
            left.end++;
            right.start++;
        } else {
            return;
        }

        lastRemovedOffset = -1;
        lastRemovedSpan = -1;
        afterPane.setCaretPosition(Math.max(0, Math.min(right.start, docLen)));
        onAfterEdited();
    }

    private int findSpanAtCaret(int caret) {
        int count = eventSpans.size();
        for (int i = 0; i < count; i++) {
            EventSpan span = eventSpans.get(i);
            if (caret >= span.start && caret < span.end) {
                return i;
            }
        }
        return count > 0 ? (count - 1) : -1;
    }

    public boolean applyPendingEdits() {
        if (!dirty) {
            return true;
        }
        return triggerSave();
    }

    private boolean triggerSave() {
        if (currentFile == null || currentPreview == null || currentPreview.baseAfterBytes == null
                || saveHandler == null || eventSpans.isEmpty()) {
            return false;
        }
        StyledDocument doc = afterPane.getStyledDocument();
        int docLen = doc.getLength();
        String fullText;
        try {
            fullText = doc.getText(0, docLen);
        } catch (BadLocationException e) {
            return false;
        }

        Map<Long, byte[]> overrides = new LinkedHashMap<Long, byte[]>();
        List<MidiFixer.InsertedEvent> insertedEvents = new ArrayList<MidiFixer.InsertedEvent>();
        Map<Long, List<long[]>> wbHighlightsOverride = new LinkedHashMap<Long, List<long[]>>();
        int count = eventSpans.size();
        int insertOrder = 0;
        try {
            Map<Long, StringBuilder> groupedText = new LinkedHashMap<Long, StringBuilder>();
            Map<Long, StringBuilder> groupedOrig = new LinkedHashMap<Long, StringBuilder>();
            Map<Long, Boolean> groupedIsWordBox = new LinkedHashMap<Long, Boolean>();
            Map<Long, List<String>> groupedWbSegs = new LinkedHashMap<Long, List<String>>();
            Map<Long, List<Long>> groupedWbTicks = new LinkedHashMap<Long, List<Long>>();
            Map<Long, List<String>> groupedWbOrigSegs = new LinkedHashMap<Long, List<String>>();
            Map<Long, List<Long>> groupedWbOrigTicks = new LinkedHashMap<Long, List<Long>>();
            Map<Long, Boolean> groupedWbHasInserted = new LinkedHashMap<Long, Boolean>();

            for (int i = 0; i < count; i++) {
                EventSpan span = eventSpans.get(i);
                int s = Math.max(0, Math.min(span.start, docLen));
                int e = Math.max(s, Math.min(span.end, docLen));
                String seg = (s < e) ? fullText.substring(s, e) : "";
                boolean isWbInserted = span.isInserted
                        && span.metaType == MidiFixer.META_WORDBOX
                        && span.anchorEventIndex >= 0;
                if (span.isInserted && !isWbInserted) {
                    byte[] encoded = MidiFixer.encodeEditedText(seg);
                    insertedEvents.add(new MidiFixer.InsertedEvent(
                            span.trackIndex, span.tick, span.metaType, encoded, insertOrder++, span.anchorEventIndex));
                } else {
                    Long key = isWbInserted
                            ? Long.valueOf((((long) span.trackIndex) << 32) | (span.anchorEventIndex & 0xFFFFFFFFL))
                            : Long.valueOf(span.event.key());
                    boolean isWb = isWbInserted
                            || (span.event != null && span.event.metaType == MidiFixer.META_WORDBOX && !span.event.chord);
                    StringBuilder cur = groupedText.get(key);
                    if (cur == null) {
                        cur = new StringBuilder();
                        groupedText.put(key, cur);
                        groupedOrig.put(key, new StringBuilder());
                        groupedIsWordBox.put(key, Boolean.valueOf(isWb));
                        if (isWb) {
                            groupedWbSegs.put(key, new ArrayList<String>());
                            groupedWbTicks.put(key, new ArrayList<Long>());
                            groupedWbOrigSegs.put(key, new ArrayList<String>());
                            groupedWbOrigTicks.put(key, new ArrayList<Long>());
                            groupedWbHasInserted.put(key, Boolean.FALSE);
                        }
                    }
                    cur.append(seg);
                    if (!isWbInserted) {
                        groupedOrig.get(key).append(span.originalText);
                    } else {
                        groupedWbHasInserted.put(key, Boolean.TRUE);
                    }
                    if (isWb) {
                        groupedWbSegs.get(key).add(seg);
                        groupedWbTicks.get(key).add(Long.valueOf(span.tick));
                        if (!isWbInserted) {
                            groupedWbOrigSegs.get(key).add(span.originalText);
                            groupedWbOrigTicks.get(key).add(Long.valueOf(span.tick));
                        }
                    }
                }
            }
            Map<Long, StringBuilder> origByKey = new LinkedHashMap<Long, StringBuilder>();
            boolean showChords = chkShowChords.isSelected();
            for (MidiFixer.PreviewEvent ev : currentPreview.afterEvents) {
                if (ev.chord && !showChords) {
                    continue;
                }
                Long k = Long.valueOf(ev.key());
                StringBuilder ob = origByKey.get(k);
                if (ob == null) {
                    ob = new StringBuilder();
                    origByKey.put(k, ob);
                }
                ob.append(MidiFixer.renderEventPayload(ev.payload, false));
            }
            for (Map.Entry<Long, StringBuilder> entry : groupedText.entrySet()) {
                Long key = entry.getKey();
                String combined = entry.getValue().toString();
                StringBuilder fullOrig = origByKey.get(key);
                String origCombined = (fullOrig != null) ? fullOrig.toString() : groupedOrig.get(key).toString();
                boolean textChanged = !combined.equals(origCombined);
                if (textChanged) {
                    overrides.put(key, MidiFixer.encodeEditedText(combined));
                }
                if (Boolean.TRUE.equals(groupedIsWordBox.get(key))) {
                    List<long[]> newHl = buildWordBoxHighlights(groupedWbSegs.get(key), groupedWbTicks.get(key));
                    List<long[]> origHl = buildWordBoxHighlights(groupedWbOrigSegs.get(key), groupedWbOrigTicks.get(key));
                    boolean hlChanged = Boolean.TRUE.equals(groupedWbHasInserted.get(key))
                            || textChanged
                            || !highlightsEqual(newHl, origHl);
                    if (hlChanged && !newHl.isEmpty()) {
                        wbHighlightsOverride.put(key, newHl);
                    }
                }
            }
        } catch (IllegalArgumentException ex) {
            JOptionPane.showMessageDialog(this,
                    ex.getMessage(),
                    "Caratteri non supportati",
                    JOptionPane.ERROR_MESSAGE);
            return false;
        }

        byte[] editedBytes = MidiFixer.applyEditedEvents(
                currentPreview.baseAfterBytes, overrides, removedEventKeys, insertedEvents, wbHighlightsOverride);
        if (saveHandler.onSaveEditedMidi(currentFile, editedBytes)) {
            undoStack.clear();
            dirty = false;
            btnUndo.setEnabled(canUndoStagedCurrent());
            btnSaveEdits.setEnabled(false);
            chkMarkers.setEnabled(true);
            chkShowChords.setEnabled(true);
            return true;
        }
        return false;
    }

    private static List<long[]> buildWordBoxHighlights(List<String> segs, List<Long> ticks) {
        List<long[]> result = new ArrayList<long[]>();
        if (segs == null || ticks == null || segs.isEmpty()) {
            return result;
        }
        StringBuilder all = new StringBuilder();
        for (String seg : segs) {
            all.append(seg);
        }
        int totalEncoded = MidiFixer.encodeEditedText(all.toString()).length;
        int visibleTotal = MidiFixer.encodeEditedText(stripTrailingNewlines(all.toString())).length;
        int cum = 0;
        for (int i = 0; i < segs.size(); i++) {
            int segLen = MidiFixer.encodeEditedText(segs.get(i)).length;
            int prevVis = Math.min(cum, visibleTotal);
            cum += segLen;
            int nextVis = Math.min(cum, visibleTotal);
            if (nextVis > prevVis) {
                result.add(new long[]{ticks.get(i).longValue(), Math.min(126, nextVis)});
            }
        }
        if (totalEncoded == 0) {
            result.clear();
        }
        return result;
    }

    private static String stripTrailingNewlines(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (c == '\n' || c == '\r') {
                end--;
            } else {
                break;
            }
        }
        return (end == s.length()) ? s : s.substring(0, end);
    }

    private static boolean highlightsEqual(List<long[]> a, List<long[]> b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i)[0] != b.get(i)[0] || a.get(i)[1] != b.get(i)[1]) {
                return false;
            }
        }
        return true;
    }
}
