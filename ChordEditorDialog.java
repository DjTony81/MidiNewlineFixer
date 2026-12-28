import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequence;
import javax.sound.midi.Sequencer;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.AbstractTableModel;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Window;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Finestra dedicata all'Editor Accordi con timeline a misure e beat:
 * - Auto-aggancio configurabile alla griglia (1/1, 1/2, 1/4, 1/8, 1/16)
 * - Trascinamento e inserimento diretto sulla timeline con riferimento testo/sillabe
 * - Supporto "NoChords"
 * - Import / Export nel formato a battute "| Cm Fm | G7 Cm Fm D7 | |"
 * - Ascolto live e salvataggio in memoria tramite "Applica"
 */
public final class ChordEditorDialog extends JDialog {

    public interface SaveCallback {
        boolean onSave(byte[] updatedMidiBytes);
    }

    private static final class LyricRef {
        final long tick;
        final String text;

        LyricRef(long tick, String text) {
            this.tick = tick;
            this.text = text;
        }
    }

    private final SaveCallback saveCallback;
    private final MidiEditorModel model;
    private MidiEditorModel.TimeSigMap timeSigMap;
    private final List<LyricRef> lyricRefs = new ArrayList<LyricRef>();
    private boolean dirty = false;

    // Transport / playback
    private Sequencer sequencer;
    private Timer playTimer;
    private long playheadTick = 0L;
    private final JButton btnPlayStop = new JButton("Play");
    private final JLabel posLabel = new JLabel("1:1:000 (tick 0)");
    private final JLabel infoLabel = new JLabel();

    // Grid / zoom controls
    private final JComboBox<MidiEditorModel.GridDivision> cmbGrid =
            new JComboBox<MidiEditorModel.GridDivision>(MidiEditorModel.GridDivision.values());
    private final JCheckBox chkSnap = new JCheckBox("Auto-aggancia alla griglia", true);
    private double pixelsPerQuarter = 80.0;

    // Table & composer
    private final ChordTableModel tableModel = new ChordTableModel();
    private final JTable chordTable = new JTable(tableModel);
    private final JSpinner spTranspose = new JSpinner(new SpinnerNumberModel(0, -12, 12, 1));
    private final JCheckBox chkPreferFlats = new JCheckBox("Bemolli (b)", false);
    private final JComboBox<MidiEditorModel.ChordFormat> cmbTargetFormat =
            new JComboBox<MidiEditorModel.ChordFormat>(MidiEditorModel.ChordFormat.values());

    // Timeline
    private final ChordTimelinePanel timelinePanel = new ChordTimelinePanel();
    private JScrollPane timelineScroll;
    private MidiEditorModel.MidiEventItem selectedChord = null;
    private boolean syncingSelection = false;

    // Bottom status
    private final JLabel statusLabel = new JLabel("Clicca/trascina gli accordi sulla timeline o usa Importa (| ... |).");
    private final JButton btnApply = new JButton("Applica");

    public ChordEditorDialog(Window owner, String fileName, byte[] midiBytes, SaveCallback saveCallback) {
        super(owner, "Editor Accordi — " + fileName, ModalityType.APPLICATION_MODAL);
        this.saveCallback = saveCallback;
        this.model = MidiEditorModel.parse(midiBytes);
        this.timeSigMap = model.buildTimeSigMap();
        loadLyricReferences(midiBytes);

        cmbGrid.setSelectedItem(MidiEditorModel.GridDivision.QUARTER);
        cmbTargetFormat.setSelectedItem(detectPreferredChordFormat());

        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                attemptClose();
            }
        });

        setLayout(new BorderLayout(6, 6));
        add(buildTopBar(), BorderLayout.NORTH);
        add(buildCenterSplit(), BorderLayout.CENTER);
        add(buildBottomBar(), BorderLayout.SOUTH);

        refreshAll();

        setPreferredSize(new Dimension(1180, 700));
        pack();
        setLocationRelativeTo(owner);
    }

    private MidiEditorModel.ChordFormat detectPreferredChordFormat() {
        List<MidiEditorModel.MidiEventItem> chords = model.getChordEvents();
        if (!chords.isEmpty()) {
            return MidiEditorModel.getChordFormat(chords.get(0));
        }
        return MidiEditorModel.ChordFormat.TEXT_META;
    }

    private void loadLyricReferences(byte[] midiBytes) {
        lyricRefs.clear();
        try {
            MidiFixer.PreviewData pd = MidiFixer.buildPreview(midiBytes, new MidiFixer.Options());
            if (pd != null && pd.beforeEvents != null) {
                for (int i = 0; i < pd.beforeEvents.size(); i++) {
                    MidiFixer.PreviewEvent pe = pd.beforeEvents.get(i);
                    if (pe.chord) {
                        continue;
                    }
                    String t = MidiFixer.renderEventPayload(pe.payload, false)
                            .replace("\r", " ").replace("\n", " ").trim();
                    if (!t.isEmpty()) {
                        lyricRefs.add(new LyricRef(pe.tick, t));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private JPanel buildTopBar() {
        JPanel outer = new JPanel(new BorderLayout(4, 4));
        outer.setBorder(BorderFactory.createEmptyBorder(6, 8, 2, 8));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        btnPlayStop.addActionListener(e -> togglePlay());
        JButton btnRewind = new JButton("|< Inizio");
        btnRewind.addActionListener(e -> seekToTick(0L));

        posLabel.setFont(new Font(Font.MONOSPACED, Font.BOLD, 12));
        infoLabel.setForeground(new Color(60, 60, 60));

        row1.add(btnPlayStop);
        row1.add(btnRewind);
        row1.add(posLabel);
        row1.add(new JLabel("   |   "));
        row1.add(infoLabel);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        row2.add(new JLabel("Griglia snap:"));
        cmbGrid.setToolTipText("Suddivisione metrica per l'auto-aggancio degli accordi (1/1, 1/2, 1/4, 1/8, 1/16)");
        cmbGrid.addActionListener(e -> timelinePanel.repaint());
        row2.add(cmbGrid);
        row2.add(chkSnap);

        JButton btnQuantizeAll = new JButton("Aggancia tutti alla griglia");
        btnQuantizeAll.setToolTipText("Quantizza tutti gli accordi esistenti alla suddivisione scelta");
        btnQuantizeAll.addActionListener(e -> quantizeAllChords());
        row2.add(btnQuantizeAll);

        row2.add(new JLabel("   Zoom:"));
        JButton btnZoomOut = new JButton("-");
        btnZoomOut.addActionListener(e -> setZoom(pixelsPerQuarter * 0.78));
        JButton btnZoomIn = new JButton("+");
        btnZoomIn.addActionListener(e -> setZoom(pixelsPerQuarter * 1.28));
        JButton btnZoomReset = new JButton("100%");
        btnZoomReset.addActionListener(e -> setZoom(80.0));
        row2.add(btnZoomOut);
        row2.add(btnZoomIn);
        row2.add(btnZoomReset);

        outer.add(row1, BorderLayout.NORTH);
        outer.add(row2, BorderLayout.SOUTH);
        return outer;
    }

    private JSplitPane buildCenterSplit() {
        // Left: chord table + quick controls
        JPanel left = new JPanel(new BorderLayout(4, 4));
        left.setBorder(BorderFactory.createTitledBorder("Elenco Accordi"));

        chordTable.setRowHeight(22);
        chordTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        chordTable.getColumnModel().getColumn(0).setPreferredWidth(36);
        chordTable.getColumnModel().getColumn(1).setPreferredWidth(82);
        chordTable.getColumnModel().getColumn(2).setPreferredWidth(70);
        chordTable.getColumnModel().getColumn(3).setPreferredWidth(88);
        chordTable.getColumnModel().getColumn(4).setPreferredWidth(92);

        chordTable.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting() || syncingSelection) {
                return;
            }
            int row = chordTable.getSelectedRow();
            if (row >= 0 && row < tableModel.rows.size()) {
                selectedChord = tableModel.rows.get(row);
                timelinePanel.scrollToTick(selectedChord.tick);
                timelinePanel.repaint();
            }
        });
        chordTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    editSelectedChord();
                }
            }
        });
        chordTable.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_DELETE) {
                    deleteSelectedChord();
                }
            }
        });

        JPanel leftActions1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        JButton btnAdd = new JButton("+ Accordo...");
        btnAdd.addActionListener(e -> openChordDialog(null, getDefaultInsertTick()));
        JButton btnAddNC = new JButton("+ NoChords");
        btnAddNC.setToolTipText("Inserisce 'NoChords' al playhead (agganciato alla griglia)");
        btnAddNC.addActionListener(e -> insertQuickNoChords(getDefaultInsertTick()));
        JButton btnEdit = new JButton("Modifica");
        btnEdit.addActionListener(e -> editSelectedChord());
        JButton btnDel = new JButton("Elimina");
        btnDel.addActionListener(e -> deleteSelectedChord());
        leftActions1.add(btnAdd);
        leftActions1.add(btnAddNC);
        leftActions1.add(btnEdit);
        leftActions1.add(btnDel);

        JPanel leftActions2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        leftActions2.add(new JLabel("Trasponi:"));
        leftActions2.add(spTranspose);
        leftActions2.add(chkPreferFlats);
        JButton btnTr = new JButton("Applica");
        btnTr.addActionListener(e -> transposeAllChords());
        leftActions2.add(btnTr);

        JPanel leftActions3 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        leftActions3.add(new JLabel("Formato:"));
        leftActions3.add(cmbTargetFormat);
        JButton btnConvert = new JButton("Converti tutti");
        btnConvert.addActionListener(e -> convertAllChordsFormat());
        leftActions3.add(btnConvert);

        JPanel leftSouth = new JPanel(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = 0; g.fill = GridBagConstraints.HORIZONTAL; g.weightx = 1.0;
        g.gridy = 0; leftSouth.add(leftActions1, g);
        g.gridy = 1; leftSouth.add(leftActions2, g);
        g.gridy = 2; leftSouth.add(leftActions3, g);

        left.add(new JScrollPane(chordTable), BorderLayout.CENTER);
        left.add(leftSouth, BorderLayout.SOUTH);

        // Right: timeline panel
        JPanel right = new JPanel(new BorderLayout(4, 4));
        right.setBorder(BorderFactory.createTitledBorder(
                "Timeline Misure / Beat — Trascina accordi (Ctrl = +successivi, Ctrl+Shift = tutti), doppio clic = aggiungi/modifica"));

        timelineScroll = new JScrollPane(timelinePanel,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_ALWAYS);
        timelineScroll.getHorizontalScrollBar().setUnitIncrement(32);
        right.add(timelineScroll, BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right);
        split.setDividerLocation(400);
        split.setResizeWeight(0.32);
        return split;
    }

    private JPanel buildBottomBar() {
        JPanel bottom = new JPanel(new BorderLayout(8, 4));
        bottom.setBorder(BorderFactory.createEmptyBorder(4, 8, 8, 8));

        JPanel leftBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        JButton btnImport = new JButton("Importa accordi (| ... |)...");
        btnImport.setToolTipText("Importa accordi dal formato a misure es. | Cm Fm | G7 Cm Fm D7 | |");
        btnImport.addActionListener(e -> openImportDialog());

        JButton btnExport = new JButton("Esporta accordi (| ... |)...");
        btnExport.setToolTipText("Esporta gli accordi nel formato a misure | ... |");
        btnExport.addActionListener(e -> openExportDialog());

        JButton btnClearAll = new JButton("Elimina tutti");
        btnClearAll.addActionListener(e -> clearAllChords());

        leftBtns.add(btnImport);
        leftBtns.add(btnExport);
        leftBtns.add(btnClearAll);

        JPanel rightBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btnApply.setFont(btnApply.getFont().deriveFont(Font.BOLD));
        btnApply.addActionListener(e -> applyChanges());
        JButton btnClose = new JButton("Chiudi");
        btnClose.addActionListener(e -> attemptClose());
        rightBtns.add(btnApply);
        rightBtns.add(btnClose);

        bottom.add(leftBtns, BorderLayout.WEST);
        bottom.add(statusLabel, BorderLayout.CENTER);
        bottom.add(rightBtns, BorderLayout.EAST);
        return bottom;
    }

    // ==================== Actions ====================

    private MidiEditorModel.GridDivision getSelectedGrid() {
        MidiEditorModel.GridDivision gd = (MidiEditorModel.GridDivision) cmbGrid.getSelectedItem();
        return (gd != null) ? gd : MidiEditorModel.GridDivision.QUARTER;
    }

    private long maybeSnap(long tick) {
        long clamped = Math.max(0L, tick);
        return chkSnap.isSelected() ? timeSigMap.snapTickToGrid(clamped, getSelectedGrid()) : clamped;
    }

    private long getDefaultInsertTick() {
        return maybeSnap(playheadTick);
    }

    private void setZoom(double newPpqPx) {
        pixelsPerQuarter = Math.max(24.0, Math.min(260.0, newPpqPx));
        timelinePanel.updatePreferredSize();
        timelinePanel.revalidate();
        timelinePanel.repaint();
    }

    private void insertQuickNoChords(long rawTick) {
        long tk = maybeSnap(rawTick);
        MidiEditorModel.ChordFormat fmt = (MidiEditorModel.ChordFormat) cmbTargetFormat.getSelectedItem();
        if (fmt == null) {
            fmt = MidiEditorModel.ChordFormat.TEXT_META;
        }
        MidiEditorModel.MidiEventItem added = model.addChordEvent(0, tk, "NoChords", fmt);
        selectedChord = added;
        markDirty("Inserito 'NoChords' a " + timeSigMap.formatMeasureBeat(tk) + ".");
        refreshAll();
        restartPlaybackIfPlaying();
    }

    private void editSelectedChord() {
        int row = chordTable.getSelectedRow();
        MidiEditorModel.MidiEventItem target = selectedChord;
        if (row >= 0 && row < tableModel.rows.size()) {
            target = tableModel.rows.get(row);
        }
        if (target == null) {
            return;
        }
        openChordDialog(target, target.tick);
    }

    private void deleteSelectedChord() {
        int row = chordTable.getSelectedRow();
        MidiEditorModel.MidiEventItem target = selectedChord;
        if (row >= 0 && row < tableModel.rows.size()) {
            target = tableModel.rows.get(row);
        }
        if (target == null) {
            return;
        }
        model.removeEvent(target);
        selectedChord = null;
        markDirty("Accordo eliminato.");
        refreshAll();
        restartPlaybackIfPlaying();
    }

    private void clearAllChords() {
        List<MidiEditorModel.MidiEventItem> chords = model.getChordEvents();
        if (chords.isEmpty()) {
            return;
        }
        int c = JOptionPane.showConfirmDialog(this,
                "Eliminare tutti i " + chords.size() + " accordi dal MIDI?",
                "Elimina tutti gli accordi", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (c != JOptionPane.YES_OPTION) {
            return;
        }
        for (int i = 0; i < chords.size(); i++) {
            model.removeEvent(chords.get(i));
        }
        selectedChord = null;
        markDirty("Eliminati tutti gli accordi (" + chords.size() + ").");
        refreshAll();
        restartPlaybackIfPlaying();
    }

    private void quantizeAllChords() {
        MidiEditorModel.GridDivision gd = getSelectedGrid();
        int moved = model.quantizeAllChords(gd);
        if (moved > 0) {
            markDirty("Agganciati " + moved + " accordi alla griglia " + gd.label + ".");
            refreshAll();
            restartPlaybackIfPlaying();
        } else {
            statusLabel.setText("Tutti gli accordi sono già allineati alla griglia " + gd.label + ".");
            statusLabel.setForeground(new Color(60, 60, 60));
        }
    }

    private void transposeAllChords() {
        int semi = ((Number) spTranspose.getValue()).intValue();
        if (semi == 0) {
            return;
        }
        int count = model.transposeAllChords(semi, chkPreferFlats.isSelected());
        spTranspose.setValue(0);
        markDirty("Trasposti " + count + " accordi di " + (semi > 0 ? "+" : "") + semi + " semitoni.");
        refreshAll();
        restartPlaybackIfPlaying();
    }

    private void convertAllChordsFormat() {
        MidiEditorModel.ChordFormat target = (MidiEditorModel.ChordFormat) cmbTargetFormat.getSelectedItem();
        if (target == null) {
            return;
        }
        int count = model.convertAllChordsFormat(target);
        if (count == 0) {
            return;
        }
        markDirty("Convertiti " + count + " accordi in " + target.label + ".");
        refreshAll();
        restartPlaybackIfPlaying();
    }

    private void openChordDialog(MidiEditorModel.MidiEventItem existing, long defaultTick) {
        String[] roots = {"C", "C#", "Db", "D", "D#", "Eb", "E", "F", "F#", "Gb", "G", "G#", "Ab", "A", "A#", "Bb", "B"};
        String[] qualities = {"", "m", "7", "m7", "maj7", "dim", "dim7", "aug", "sus4", "sus2", "6", "m6", "9", "add9", "m7b5", "5"};
        String[] basses = {"", "C", "C#", "Db", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B"};

        JTextField txtChord = new JTextField(existing != null ? MidiEditorModel.getChordText(existing) : "C", 16);
        JComboBox<String> cmbRoot = new JComboBox<String>(roots);
        JComboBox<String> cmbQual = new JComboBox<String>(qualities);
        JComboBox<String> cmbBass = new JComboBox<String>(basses);

        Runnable compose = () -> {
            String r = (String) cmbRoot.getSelectedItem();
            String q = (String) cmbQual.getSelectedItem();
            String b = (String) cmbBass.getSelectedItem();
            StringBuilder sb = new StringBuilder();
            if (r != null) sb.append(r);
            if (q != null) sb.append(q);
            if (b != null && !b.isEmpty()) sb.append('/').append(b);
            txtChord.setText(sb.toString());
        };
        cmbRoot.addActionListener(e -> compose.run());
        cmbQual.addActionListener(e -> compose.run());
        cmbBass.addActionListener(e -> compose.run());

        JButton btnNoChords = new JButton("NoChords");
        btnNoChords.addActionListener(e -> txtChord.setText("NoChords"));

        long initTick = (existing != null) ? existing.tick : maybeSnap(defaultTick);
        MidiEditorModel.MeasureInfo initMi = timeSigMap.getMeasureAtTick(initTick);
        int initMaxBeat = initMi.effectiveBeatCount();
        int initBeat = Math.min(initMaxBeat, (int) ((initTick - initMi.startTick) / initMi.beatTicks) + 1);

        JSpinner spTrack = new JSpinner(new SpinnerNumberModel(
                existing != null ? existing.trackIndex : 0, 0, Math.max(0, model.getTrackCount() - 1), 1));
        JSpinner spMeasure = new JSpinner(new SpinnerNumberModel(initMi.measureNumber, 1, 9999, 1));
        SpinnerNumberModel beatSpinnerModel = new SpinnerNumberModel(initBeat, 1, initMaxBeat, 1);
        JSpinner spBeat = new JSpinner(beatSpinnerModel);
        JSpinner spTick = new JSpinner(new SpinnerNumberModel((double) initTick, 0.0, (double) Long.MAX_VALUE, 1.0));
        JCheckBox chkApplySnap = new JCheckBox("Aggancia a " + getSelectedGrid().label,
                existing == null && chkSnap.isSelected());

        final boolean[] syncingPos = {false};
        Runnable fromMeasureBeat = () -> {
            if (syncingPos[0]) return;
            syncingPos[0] = true;
            try {
                int m = ((Number) spMeasure.getValue()).intValue();
                int b = ((Number) spBeat.getValue()).intValue();
                MidiEditorModel.MeasureInfo mi = timeSigMap.getMeasure(m);
                int maxB = mi.effectiveBeatCount();
                beatSpinnerModel.setMaximum(Integer.valueOf(maxB));
                if (b > maxB) {
                    b = maxB;
                    spBeat.setValue(Integer.valueOf(b));
                }
                long tk = mi.startTick + Math.max(0, b - 1) * mi.beatTicks;
                if (tk >= mi.endTick()) {
                    tk = Math.max(mi.startTick, mi.endTick() - 1L);
                }
                spTick.setValue((double) tk);
            } finally {
                syncingPos[0] = false;
            }
        };
        spMeasure.addChangeListener(e -> fromMeasureBeat.run());
        spBeat.addChangeListener(e -> fromMeasureBeat.run());

        JComboBox<MidiEditorModel.ChordFormat> cmbFmt =
                new JComboBox<MidiEditorModel.ChordFormat>(MidiEditorModel.ChordFormat.values());
        if (existing != null) {
            cmbFmt.setSelectedItem(MidiEditorModel.getChordFormat(existing));
        } else {
            cmbFmt.setSelectedItem(cmbTargetFormat.getSelectedItem());
        }

        JPanel composerRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        composerRow.add(cmbRoot);
        composerRow.add(cmbQual);
        composerRow.add(new JLabel("/"));
        composerRow.add(cmbBass);
        composerRow.add(btnNoChords);

        JPanel posRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        posRow.add(new JLabel("Misura:"));
        posRow.add(spMeasure);
        posRow.add(new JLabel("Beat:"));
        posRow.add(spBeat);

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.insets = new Insets(4, 4, 4, 4);
        g.anchor = GridBagConstraints.WEST;
        g.fill = GridBagConstraints.HORIZONTAL;

        int row = 0;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Accordo:"), g);
        g.gridx = 1; form.add(txtChord, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Compositore:"), g);
        g.gridx = 1; form.add(composerRow, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Posizione:"), g);
        g.gridx = 1; form.add(posRow, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Tick:"), g);
        g.gridx = 1; form.add(spTick, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel(""), g);
        g.gridx = 1; form.add(chkApplySnap, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Formato:"), g);
        g.gridx = 1; form.add(cmbFmt, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Traccia:"), g);
        g.gridx = 1; form.add(spTrack, g);

        int res = JOptionPane.showConfirmDialog(this, form,
                existing == null ? "Aggiungi accordo" : "Modifica accordo",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (res != JOptionPane.OK_OPTION) {
            return;
        }
        String sym = txtChord.getText().trim();
        if (sym.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Inserisci un simbolo di accordo (es. Cm, G7/B, NoChords).",
                    "Accordo vuoto", JOptionPane.WARNING_MESSAGE);
            return;
        }
        long tk = Math.max(0L, ((Number) spTick.getValue()).longValue());
        if (chkApplySnap.isSelected()) {
            tk = timeSigMap.snapTickToGrid(tk, getSelectedGrid());
        }
        int trk = ((Number) spTrack.getValue()).intValue();
        MidiEditorModel.ChordFormat fmt = (MidiEditorModel.ChordFormat) cmbFmt.getSelectedItem();
        if (fmt == null) {
            fmt = MidiEditorModel.ChordFormat.TEXT_META;
        }
        if (existing == null) {
            selectedChord = model.addChordEvent(trk, tk, sym, fmt);
            markDirty("Aggiunto accordo '" + sym + "' a " + timeSigMap.formatMeasureBeat(tk) + ".");
        } else {
            existing.tick = tk;
            MidiEditorModel.setChordEventData(existing, sym, fmt);
            model.moveEventToTrack(existing, trk);
            selectedChord = existing;
            markDirty("Aggiornato accordo '" + sym + "'.");
        }
        refreshAll();
        restartPlaybackIfPlaying();
    }

    // ==================== Import / Export "| Cm Fm | G7 Cm Fm D7 | |" ====================

    private void openImportDialog() {
        JTextArea txtArea = new JTextArea(10, 56);
        txtArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        txtArea.setText("| Cm Fm | G7 Cm Fm D7 |  | NoChords |");

        JSpinner spStartMeasure = new JSpinner(new SpinnerNumberModel(1, 1, 9999, 1));
        JSpinner spTrack = new JSpinner(new SpinnerNumberModel(0, 0, Math.max(0, model.getTrackCount() - 1), 1));
        JComboBox<MidiEditorModel.ChordFormat> cmbFmt =
                new JComboBox<MidiEditorModel.ChordFormat>(MidiEditorModel.ChordFormat.values());
        cmbFmt.setSelectedItem(cmbTargetFormat.getSelectedItem());
        JCheckBox chkReplace = new JCheckBox("Sostituisci gli accordi esistenti", true);
        JLabel previewLbl = new JLabel(" ");
        previewLbl.setForeground(new Color(0, 90, 140));

        Runnable updatePreview = () -> {
            String t = txtArea.getText();
            int measures = 0;
            int chords = 0;
            String[] lines = t.replace("\r\n", "\n").replace('\r', '\n').split("\n");
            for (int li = 0; li < lines.length; li++) {
                String ln = lines[li].trim();
                if (ln.isEmpty() || ln.startsWith("#") || ln.startsWith("//")) continue;
                String[] parts = (ln.indexOf('|') >= 0) ? ln.split("\\|", -1) : new String[]{ln};
                int s = (ln.indexOf('|') >= 0 && parts.length > 0 && parts[0].trim().isEmpty()) ? 1 : 0;
                int e = (ln.indexOf('|') >= 0 && parts.length > s && parts[parts.length - 1].trim().isEmpty())
                        ? parts.length - 1 : parts.length;
                for (int pi = s; pi < e; pi++) {
                    measures++;
                    String c = parts[pi].trim();
                    if (!c.isEmpty()) {
                        String[] toks = c.split("\\s+");
                        for (int ti = 0; ti < toks.length; ti++) {
                            String tok = toks[ti].trim();
                            if (!tok.isEmpty() && !tok.equals("-") && !tok.equals(".")) {
                                chords++;
                            }
                        }
                    }
                }
            }
            previewLbl.setText("Anteprima: " + measures + " misure rilevate, " + chords + " accordi da inserire.");
        };
        txtArea.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { updatePreview.run(); }
            @Override public void removeUpdate(DocumentEvent e) { updatePreview.run(); }
            @Override public void changedUpdate(DocumentEvent e) { updatePreview.run(); }
        });
        updatePreview.run();

        JButton btnLoadFile = new JButton("Carica da file .txt...");
        btnLoadFile.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setFileFilter(new FileNameExtensionFilter("File testo accordi (*.txt)", "txt"));
            if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                File f = fc.getSelectedFile();
                try {
                    byte[] bytes = Files.readAllBytes(f.toPath());
                    txtArea.setText(new String(bytes, StandardCharsets.UTF_8));
                } catch (Exception ex) {
                    JOptionPane.showMessageDialog(this, "Errore lettura file: " + ex.getMessage(),
                            "Errore", JOptionPane.ERROR_MESSAGE);
                }
            }
        });

        JPanel topInfo = new JPanel(new BorderLayout(4, 4));
        JLabel help = new JLabel("<html>Formato: <b>|</b> separa le misure; il numero di accordi nella misura determina i beat "
                + "(es. <code>| Cm Fm | G7 Cm Fm D7 | |</code>). Usa <b>NoChords</b> per nessun accordo e <b>-</b> per saltare un beat.</html>");
        topInfo.add(help, BorderLayout.CENTER);
        topInfo.add(btnLoadFile, BorderLayout.EAST);

        JPanel opts = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        opts.add(new JLabel("Da misura:"));
        opts.add(spStartMeasure);
        opts.add(new JLabel("Formato:"));
        opts.add(cmbFmt);
        opts.add(new JLabel("Traccia:"));
        opts.add(spTrack);
        opts.add(chkReplace);

        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.add(topInfo, BorderLayout.NORTH);
        panel.add(new JScrollPane(txtArea), BorderLayout.CENTER);
        JPanel south = new JPanel(new BorderLayout(4, 4));
        south.add(opts, BorderLayout.NORTH);
        south.add(previewLbl, BorderLayout.SOUTH);
        panel.add(south, BorderLayout.SOUTH);

        int res = JOptionPane.showConfirmDialog(this, panel, "Importa accordi (| ... |)",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (res != JOptionPane.OK_OPTION) {
            return;
        }
        MidiEditorModel.ChordFormat fmt = (MidiEditorModel.ChordFormat) cmbFmt.getSelectedItem();
        int startM = ((Number) spStartMeasure.getValue()).intValue();
        int trk = ((Number) spTrack.getValue()).intValue();
        MidiEditorModel.ChordSheetImportResult r = model.importChordSheet(
                txtArea.getText(), startM, fmt, trk, chkReplace.isSelected());
        if (r.measuresParsed == 0) {
            JOptionPane.showMessageDialog(this,
                    "Nessuna misura valida trovata nel testo da importare.",
                    "Importazione vuota", JOptionPane.WARNING_MESSAGE);
            return;
        }
        selectedChord = null;
        markDirty("Importati " + r.chordsAdded + " accordi su " + r.measuresParsed + " misure.");
        refreshAll();
        restartPlaybackIfPlaying();
    }

    private void openExportDialog() {
        JSpinner spBarsPerLine = new JSpinner(new SpinnerNumberModel(4, 1, 16, 1));
        JTextArea txtArea = new JTextArea(12, 58);
        txtArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        txtArea.setEditable(true);
        txtArea.setText(model.exportChordSheet(4));

        spBarsPerLine.addChangeListener(e -> {
            int bpl = ((Number) spBarsPerLine.getValue()).intValue();
            txtArea.setText(model.exportChordSheet(bpl));
        });

        JButton btnSaveFile = new JButton("Salva su file .txt...");
        btnSaveFile.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setFileFilter(new FileNameExtensionFilter("File testo accordi (*.txt)", "txt"));
            if (fc.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
                File f = fc.getSelectedFile();
                if (!f.getName().toLowerCase().endsWith(".txt")) {
                    f = new File(f.getParentFile(), f.getName() + ".txt");
                }
                if (f.exists()) {
                    int ov = JOptionPane.showConfirmDialog(this,
                            "Il file esiste già:\n" + f.getAbsolutePath() + "\nVuoi sovrascriverlo?",
                            "Conferma sovrascrittura", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                    if (ov != JOptionPane.YES_OPTION) {
                        return;
                    }
                }
                try {
                    Files.write(f.toPath(), txtArea.getText().getBytes(StandardCharsets.UTF_8));
                    JOptionPane.showMessageDialog(this, "Accordi esportati in:\n" + f.getAbsolutePath(),
                            "Esportazione completata", JOptionPane.INFORMATION_MESSAGE);
                } catch (Exception ex) {
                    JOptionPane.showMessageDialog(this, "Errore scrittura file: " + ex.getMessage(),
                            "Errore", JOptionPane.ERROR_MESSAGE);
                }
            }
        });

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        top.add(new JLabel("Misure per riga:"));
        top.add(spBarsPerLine);
        top.add(btnSaveFile);

        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.add(top, BorderLayout.NORTH);
        panel.add(new JScrollPane(txtArea), BorderLayout.CENTER);

        JOptionPane.showMessageDialog(this, panel, "Esporta accordi (| ... |)", JOptionPane.PLAIN_MESSAGE);
    }

    // ==================== Playback ====================

    private void togglePlay() {
        if (sequencer != null && sequencer.isRunning()) {
            stopPlayback();
            return;
        }
        startPlayback(playheadTick);
    }

    private void startPlayback(long startTick) {
        stopPlayback();
        try {
            byte[] smf = model.toSmfBytes();
            Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(smf));
            sequencer = MidiSystem.getSequencer();
            sequencer.open();
            sequencer.setSequence(seq);
            long clamped = Math.max(0L, Math.min(seq.getTickLength(), startTick));
            sequencer.setTickPosition(clamped);
            sequencer.start();
            btnPlayStop.setText("Stop");
            playTimer = new Timer(50, e -> {
                if (sequencer == null || !sequencer.isRunning()) {
                    stopPlayback();
                    return;
                }
                playheadTick = sequencer.getTickPosition();
                updatePlayheadLabel();
                timelinePanel.repaint();
            });
            playTimer.start();
        } catch (Exception ex) {
            stopPlayback();
            JOptionPane.showMessageDialog(this, "Impossibile avviare la riproduzione MIDI: " + ex.getMessage(),
                    "Riproduzione", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void restartPlaybackIfPlaying() {
        if (sequencer != null && sequencer.isRunning()) {
            long cur = sequencer.getTickPosition();
            startPlayback(cur);
        }
    }

    private void stopPlayback() {
        if (playTimer != null) {
            playTimer.stop();
            playTimer = null;
        }
        if (sequencer != null) {
            try {
                if (sequencer.isRunning()) {
                    sequencer.stop();
                }
                sequencer.close();
            } catch (Exception ignored) {
            }
            sequencer = null;
        }
        btnPlayStop.setText("Play");
    }

    private void seekToTick(long tick) {
        playheadTick = Math.max(0L, tick);
        if (sequencer != null && sequencer.isOpen()) {
            sequencer.setTickPosition(Math.min(sequencer.getTickLength(), playheadTick));
        }
        updatePlayheadLabel();
        timelinePanel.repaint();
    }

    private void updatePlayheadLabel() {
        posLabel.setText(timeSigMap.formatMeasureBeat(playheadTick) + " (tick " + playheadTick + ")");
    }

    // ==================== Refresh / Apply / Close ====================

    private void refreshAll() {
        timeSigMap = model.buildTimeSigMap();
        tableModel.reload();
        List<MidiEditorModel.MidiEventItem> chords = tableModel.rows;
        long maxTick = Math.max(model.getMaxTick(), timeSigMap.getMeasure(4).endTick());
        int totalMeasures = timeSigMap.getMeasureAtTick(maxTick).measureNumber;
        infoLabel.setText("PPQ " + timeSigMap.getPpq() + "  |  Misure: " + totalMeasures
                + "  |  Accordi: " + chords.size()
                + "  |  BPM: " + String.format(java.util.Locale.US, "%.1f", model.getInitialBpm()));
        updatePlayheadLabel();

        if (selectedChord != null) {
            syncingSelection = true;
            try {
                int idx = chords.indexOf(selectedChord);
                if (idx >= 0) {
                    chordTable.setRowSelectionInterval(idx, idx);
                } else {
                    selectedChord = null;
                }
            } finally {
                syncingSelection = false;
            }
        }
        timelinePanel.updatePreferredSize();
        timelinePanel.revalidate();
        timelinePanel.repaint();
    }

    private void markDirty(String msg) {
        dirty = true;
        statusLabel.setText(msg + " (clicca 'Applica' per confermare in memoria)");
        statusLabel.setForeground(new Color(160, 80, 0));
    }

    private void applyChanges() {
        stopPlayback();
        try {
            byte[] updated = model.toFileBytes();
            boolean ok = (saveCallback == null) || saveCallback.onSave(updated);
            if (ok) {
                dirty = false;
                statusLabel.setText("Accordi applicati in memoria (usa 'Elabora/Salva' per scrivere su disco).");
                statusLabel.setForeground(new Color(0, 120, 0));
            }
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Errore durante l'applicazione degli accordi: " + ex.getMessage(),
                    "Errore", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void attemptClose() {
        if (dirty) {
            int c = JOptionPane.showConfirmDialog(this,
                    "Ci sono modifiche non applicate nell'Editor Accordi.\nVuoi chiudere senza applicarle?",
                    "Chiudi Editor Accordi", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (c != JOptionPane.YES_OPTION) {
                return;
            }
        }
        stopPlayback();
        dispose();
    }

    // ==================== Table Model ====================

    private final class ChordTableModel extends AbstractTableModel {
        private final String[] COLS = {"#", "Misura:Beat", "Tick", "Accordo", "Formato"};
        private List<MidiEditorModel.MidiEventItem> rows = new ArrayList<MidiEditorModel.MidiEventItem>();

        void reload() {
            rows = model.getChordEvents();
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }

        @Override
        public Object getValueAt(int r, int c) {
            MidiEditorModel.MidiEventItem ev = rows.get(r);
            switch (c) {
                case 0: return r + 1;
                case 1: return timeSigMap.formatMeasureBeat(ev.tick);
                case 2: return ev.tick;
                case 3: return MidiEditorModel.getChordText(ev);
                case 4: return MidiEditorModel.getChordFormat(ev).label;
                default: return "";
            }
        }
    }

    // ==================== Timeline Panel ====================

    static final int DRAG_MODE_SINGLE = 0;
    static final int DRAG_MODE_FOLLOWING = 1;
    static final int DRAG_MODE_ALL = 2;
    private static final long MAX_MIDI_VLQ_TICK = 0x0FFFFFFFL;

    static long computeGroupDragDelta(List<MidiEditorModel.MidiEventItem> chords,
            int anchorIdx, long targetAnchorTick, int dragMode) {
        if (chords == null || anchorIdx < 0 || anchorIdx >= chords.size()) {
            return 0L;
        }
        int from = (dragMode == DRAG_MODE_ALL) ? 0 : anchorIdx;
        int to = (dragMode == DRAG_MODE_SINGLE) ? anchorIdx : (chords.size() - 1);
        long minOrig = Long.MAX_VALUE;
        long maxOrig = Long.MIN_VALUE;
        for (int i = from; i <= to; i++) {
            long t = chords.get(i).tick;
            if (t < minOrig) {
                minOrig = t;
            }
            if (t > maxOrig) {
                maxOrig = t;
            }
        }
        long rawDelta = targetAnchorTick - chords.get(anchorIdx).tick;
        long minDelta = -minOrig;
        long maxDelta = MAX_MIDI_VLQ_TICK - maxOrig;
        return Math.max(minDelta, Math.min(maxDelta, rawDelta));
    }

    static int applyGroupDrag(List<MidiEditorModel.MidiEventItem> chords,
            int anchorIdx, long targetAnchorTick, int dragMode) {
        long delta = computeGroupDragDelta(chords, anchorIdx, targetAnchorTick, dragMode);
        if (delta == 0L) {
            return 0;
        }
        int from = (dragMode == DRAG_MODE_ALL) ? 0 : anchorIdx;
        int to = (dragMode == DRAG_MODE_SINGLE) ? anchorIdx : (chords.size() - 1);
        int count = 0;
        for (int i = from; i <= to; i++) {
            chords.get(i).tick += delta;
            count++;
        }
        return count;
    }

    private final class ChordTimelinePanel extends JPanel {
        private static final int LEFT_MARGIN = 16;
        private static final int RULER_HEIGHT = 42;
        private static final int CHORD_LANE_TOP = 54;
        private static final int CHORD_LANE_HEIGHT = 74;
        private static final int LYRIC_LANE_TOP = 148;
        private static final int LYRIC_LANE_HEIGHT = 48;

        private final List<Rectangle> chordRects = new ArrayList<Rectangle>();
        private final List<MidiEditorModel.MidiEventItem> chordRectItems = new ArrayList<MidiEditorModel.MidiEventItem>();

        private MidiEditorModel.MidiEventItem draggingChord = null;
        private int draggingAnchorIdx = -1;
        private int dragGroupMode = DRAG_MODE_SINGLE;
        private long dragDelta = 0L;
        private long dragPreviewTick = -1L;
        private int dragStartX = 0;
        private boolean dragMoved = false;

        ChordTimelinePanel() {
            setBackground(Color.WHITE);
            MouseAdapter ma = new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    if (e.getY() <= RULER_HEIGHT) {
                        seekToTick(xToTick(e.getX()));
                        return;
                    }
                    MidiEditorModel.MidiEventItem hit = findChordAt(e.getX(), e.getY());
                    if (hit != null) {
                        selectedChord = hit;
                        draggingChord = hit;
                        draggingAnchorIdx = tableModel.rows.indexOf(hit);
                        dragGroupMode = DRAG_MODE_SINGLE;
                        dragDelta = 0L;
                        dragPreviewTick = hit.tick;
                        dragStartX = e.getX();
                        dragMoved = false;
                        syncTableSelection();
                        repaint();
                        return;
                    }
                    // Clicked empty space: move playhead to snapped grid position
                    long clickedTick = maybeSnap(xToTick(e.getX()));
                    seekToTick(clickedTick);
                }

                @Override
                public void mouseDragged(MouseEvent e) {
                    if (draggingChord == null) {
                        return;
                    }
                    if (Math.abs(e.getX() - dragStartX) > 3) {
                        dragMoved = true;
                    }
                    if (dragMoved) {
                        dragGroupMode = e.isControlDown()
                                ? (e.isShiftDown() ? DRAG_MODE_ALL : DRAG_MODE_FOLLOWING)
                                : DRAG_MODE_SINGLE;
                        long snapped = maybeSnap(xToTick(e.getX()));
                        dragDelta = computeGroupDragDelta(tableModel.rows, draggingAnchorIdx, snapped, dragGroupMode);
                        dragPreviewTick = draggingChord.tick + dragDelta;
                        setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
                        repaint();
                    }
                }

                @Override
                public void mouseReleased(MouseEvent e) {
                    setCursor(Cursor.getDefaultCursor());
                    if (draggingChord != null && dragMoved && dragPreviewTick >= 0L && dragDelta != 0L) {
                        int mode = dragGroupMode;
                        long delta = dragDelta;
                        int movedCount = applyGroupDrag(tableModel.rows, draggingAnchorIdx, dragPreviewTick, mode);
                        if (movedCount > 0) {
                            if (mode == DRAG_MODE_ALL) {
                                markDirty("Spostati tutti i " + movedCount + " accordi di "
                                        + (delta >= 0 ? "+" : "") + delta + " tick.");
                            } else if (mode == DRAG_MODE_FOLLOWING) {
                                markDirty("Spostati " + movedCount + " accordi (da questo in poi) di "
                                        + (delta >= 0 ? "+" : "") + delta + " tick.");
                            } else {
                                markDirty("Spostato accordo '" + MidiEditorModel.getChordText(draggingChord)
                                        + "' a " + timeSigMap.formatMeasureBeat(dragPreviewTick) + ".");
                            }
                            draggingChord = null;
                            draggingAnchorIdx = -1;
                            dragGroupMode = DRAG_MODE_SINGLE;
                            dragDelta = 0L;
                            dragPreviewTick = -1L;
                            refreshAll();
                            restartPlaybackIfPlaying();
                            return;
                        }
                    }
                    draggingChord = null;
                    draggingAnchorIdx = -1;
                    dragGroupMode = DRAG_MODE_SINGLE;
                    dragDelta = 0L;
                    dragPreviewTick = -1L;
                    repaint();
                }

                @Override
                public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() != 2 || e.getY() <= RULER_HEIGHT) {
                        return;
                    }
                    MidiEditorModel.MidiEventItem hit = findChordAt(e.getX(), e.getY());
                    if (hit != null) {
                        selectedChord = hit;
                        syncTableSelection();
                        openChordDialog(hit, hit.tick);
                    } else if (e.getY() >= CHORD_LANE_TOP && e.getY() <= CHORD_LANE_TOP + CHORD_LANE_HEIGHT) {
                        long tk = maybeSnap(xToTick(e.getX()));
                        openChordDialog(null, tk);
                    }
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
        }

        private void syncTableSelection() {
            if (selectedChord == null) {
                return;
            }
            syncingSelection = true;
            try {
                int idx = tableModel.rows.indexOf(selectedChord);
                if (idx >= 0) {
                    chordTable.setRowSelectionInterval(idx, idx);
                    chordTable.scrollRectToVisible(chordTable.getCellRect(idx, 0, true));
                }
            } finally {
                syncingSelection = false;
            }
        }

        private int tickToX(long tick) {
            return LEFT_MARGIN + (int) Math.round((tick * pixelsPerQuarter) / (double) timeSigMap.getPpq());
        }

        private long xToTick(int x) {
            double px = Math.max(0.0, x - LEFT_MARGIN);
            return Math.max(0L, Math.round((px * timeSigMap.getPpq()) / pixelsPerQuarter));
        }

        private MidiEditorModel.MidiEventItem findChordAt(int x, int y) {
            for (int i = chordRects.size() - 1; i >= 0; i--) {
                if (chordRects.get(i).contains(x, y)) {
                    return chordRectItems.get(i);
                }
            }
            return null;
        }

        void scrollToTick(long tick) {
            if (timelineScroll == null) {
                return;
            }
            int x = tickToX(tick);
            int viewW = timelineScroll.getViewport().getWidth();
            int targetX = Math.max(0, x - viewW / 3);
            scrollRectToVisible(new Rectangle(targetX, 0, Math.max(100, viewW), getHeight()));
        }

        void updatePreferredSize() {
            long maxTick = Math.max(model.getMaxTick(), timeSigMap.getMeasure(8).endTick());
            long paddedTick = maxTick + timeSigMap.getPpq() * 8L;
            int w = Math.max(700, tickToX(paddedTick) + 40);
            int h = LYRIC_LANE_TOP + LYRIC_LANE_HEIGHT + 40;
            setPreferredSize(new Dimension(w, h));
        }

        @Override
        protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            Rectangle clip = g.getClipBounds();
            int clipL = (clip != null) ? clip.x : 0;
            int clipR = (clip != null) ? (clip.x + clip.width) : getWidth();
            int h = getHeight();

            // Lane backgrounds
            g.setColor(new Color(242, 244, 248));
            g.fillRect(clipL, 0, clipR - clipL, RULER_HEIGHT);
            g.setColor(new Color(250, 252, 255));
            g.fillRect(clipL, CHORD_LANE_TOP, clipR - clipL, CHORD_LANE_HEIGHT);
            g.setColor(new Color(248, 248, 246));
            g.fillRect(clipL, LYRIC_LANE_TOP, clipR - clipL, LYRIC_LANE_HEIGHT);

            // Lane borders & captions
            g.setColor(new Color(210, 215, 224));
            g.drawLine(clipL, RULER_HEIGHT, clipR, RULER_HEIGHT);
            g.drawLine(clipL, CHORD_LANE_TOP, clipR, CHORD_LANE_TOP);
            g.drawLine(clipL, CHORD_LANE_TOP + CHORD_LANE_HEIGHT, clipR, CHORD_LANE_TOP + CHORD_LANE_HEIGHT);
            g.drawLine(clipL, LYRIC_LANE_TOP, clipR, LYRIC_LANE_TOP);
            g.drawLine(clipL, LYRIC_LANE_TOP + LYRIC_LANE_HEIGHT, clipR, LYRIC_LANE_TOP + LYRIC_LANE_HEIGHT);

            // Grid lines (measures, beats, snap subdivisions)
            long maxTick = Math.max(model.getMaxTick(), timeSigMap.getMeasure(8).endTick()) + timeSigMap.getPpq() * 4L;
            List<MidiEditorModel.MeasureInfo> measures = timeSigMap.getMeasuresUpToTick(maxTick);
            MidiEditorModel.GridDivision grid = getSelectedGrid();

            Font barFont = new Font(Font.SANS_SERIF, Font.BOLD, 11);
            Font beatFont = new Font(Font.SANS_SERIF, Font.PLAIN, 9);
            int prevNum = -1, prevDen = -1;

            for (int i = 0; i < measures.size(); i++) {
                MidiEditorModel.MeasureInfo mi = measures.get(i);
                int mx = tickToX(mi.startTick);
                int mxEnd = tickToX(mi.endTick());
                if (mxEnd < clipL - 20) continue;
                if (mx > clipR + 20) break;

                // Snap subdivision lines inside measure (exact double step to avoid triplet drift)
                double step = timeSigMap.gridStepTicksExact(grid, mi);
                if (step > 0.0 && step < mi.lengthTicks) {
                    g.setColor(new Color(236, 239, 245));
                    for (int k = 1; k < 256; k++) {
                        long t = mi.startTick + Math.round(k * step);
                        if (t >= mi.endTick()) {
                            break;
                        }
                        int sx = tickToX(t);
                        g.drawLine(sx, RULER_HEIGHT, sx, h);
                    }
                }

                // Beat lines (highlight every 3rd eighth in compound meters like 6/8, 9/8, 12/8)
                g.setFont(beatFont);
                boolean compound = mi.isCompoundMeter();
                for (int b = 1; b < mi.numerator; b++) {
                    long bt = mi.startTick + b * mi.beatTicks;
                    if (bt >= mi.endTick()) {
                        break;
                    }
                    int bx = tickToX(bt);
                    boolean strongCompoundBeat = compound && (b % 3 == 0);
                    g.setColor(strongCompoundBeat ? new Color(195, 202, 218) : new Color(220, 224, 232));
                    g.drawLine(bx, RULER_HEIGHT - 10, bx, h);
                    g.setColor(strongCompoundBeat ? new Color(80, 90, 110) : new Color(120, 128, 140));
                    g.drawString(String.valueOf(b + 1), bx + 2, RULER_HEIGHT - 4);
                }

                // Barline
                g.setColor(new Color(150, 160, 175));
                g.drawLine(mx, 0, mx, h);

                g.setFont(barFont);
                g.setColor(new Color(40, 50, 70));
                String lbl = String.valueOf(mi.measureNumber);
                if (mi.numerator != prevNum || mi.denominator != prevDen) {
                    lbl += " (" + mi.numerator + "/" + mi.denominator + ")";
                    prevNum = mi.numerator;
                    prevDen = mi.denominator;
                }
                g.drawString(lbl, mx + 4, 16);
            }

            // Lyric reference lane
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
            g.setColor(new Color(110, 110, 110));
            for (int i = 0; i < lyricRefs.size(); i++) {
                LyricRef lr = lyricRefs.get(i);
                int lx = tickToX(lr.tick);
                if (lx < clipL - 80 || lx > clipR + 20) continue;
                g.setColor(new Color(195, 195, 190));
                g.drawLine(lx, LYRIC_LANE_TOP + 2, lx, LYRIC_LANE_TOP + 12);
                g.setColor(new Color(85, 85, 85));
                g.drawString(lr.text, lx + 2, LYRIC_LANE_TOP + 30);
            }

            // Chord pills
            chordRects.clear();
            chordRectItems.clear();
            List<MidiEditorModel.MidiEventItem> chords = tableModel.rows;
            Font chordFont = new Font(Font.SANS_SERIF, Font.BOLD, 12);
            g.setFont(chordFont);
            FontMetrics fm = g.getFontMetrics();

            for (int i = 0; i < chords.size(); i++) {
                MidiEditorModel.MidiEventItem ev = chords.get(i);
                boolean inDragGroup = (draggingChord != null && dragMoved && draggingAnchorIdx >= 0
                        && (dragGroupMode == DRAG_MODE_ALL
                            || (dragGroupMode == DRAG_MODE_FOLLOWING && i >= draggingAnchorIdx)
                            || ev == draggingChord));
                long drawTick = inDragGroup ? (ev.tick + dragDelta) : ev.tick;
                int x = tickToX(drawTick);
                String text = MidiEditorModel.getChordText(ev);
                if (text.isEmpty()) text = "NoChords";
                int pillW = Math.max(46, fm.stringWidth(text) + 16);
                int pillH = 30;
                int y = CHORD_LANE_TOP + 22;

                Rectangle rect = new Rectangle(x, y, pillW, pillH);
                chordRects.add(rect);
                chordRectItems.add(ev);

                if (x + pillW < clipL - 10 || x > clipR + 10) continue;

                boolean isNoChord = MidiEditorModel.isNoChordSymbol(text);
                boolean isSel = (ev == selectedChord);

                // Guide line to ruler
                g.setColor(isNoChord ? new Color(180, 140, 80) : new Color(70, 125, 200));
                g.drawLine(x, RULER_HEIGHT, x, y);

                Color fill = isNoChord
                        ? (isSel ? new Color(235, 195, 120) : new Color(245, 228, 190))
                        : (isSel ? new Color(55, 120, 215) : new Color(215, 232, 255));
                Color border = (isSel || inDragGroup)
                        ? new Color(220, 95, 0)
                        : (isNoChord ? new Color(165, 120, 50) : new Color(70, 120, 190));
                Color fg = (isSel && !isNoChord) ? Color.WHITE : new Color(25, 35, 55);

                g.setColor(fill);
                g.fillRoundRect(x, y, pillW, pillH, 8, 8);
                g.setColor(border);
                g.setStroke(new BasicStroke((isSel || inDragGroup) ? 2.2f : 1.2f));
                g.drawRoundRect(x, y, pillW, pillH, 8, 8);
                g.setStroke(new BasicStroke(1.0f));

                g.setColor(fg);
                g.drawString(text, x + 8, y + 19);
            }

            // Drag snap preview line
            if (draggingChord != null && dragPreviewTick >= 0L) {
                int dx = tickToX(dragPreviewTick);
                g.setColor(new Color(230, 110, 0));
                g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0, new float[]{4, 4}, 0));
                g.drawLine(dx, 0, dx, h);
                g.setStroke(new BasicStroke(1.0f));
            }

            // Playhead
            int px = tickToX(playheadTick);
            g.setColor(new Color(215, 35, 35));
            g.setStroke(new BasicStroke(2.0f));
            g.drawLine(px, 0, px, h);
            g.setStroke(new BasicStroke(1.0f));
        }
    }
}
