import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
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
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequence;
import javax.sound.midi.Sequencer;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SpinnerNumberModel;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.ListSelectionModel;
import javax.swing.Timer;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.ListSelectionListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;

/**
 * Advanced interactive piano-roll editor for snapping MIDI Lyric/Text syllables
 * directly onto MIDI melody notes (click-to-snap, drag-to-snap, sequential snap,
 * auto-snap, and synchronized MIDI playback).
 */
public class SyllableNoteEditorDialog extends JDialog {

    public interface SaveCallback {
        boolean onSave(byte[] updatedMidiBytes);
    }

    private static final String[] NOTE_NAMES = {
            "C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"
    };

    private static final int LYRIC_LANE_HEIGHT = 48;
    private static final int ROW_HEIGHT = 14;
    private static final int KEY_WIDTH = 46;
    private static final int RULER_HEIGHT = 24;
    private static final long MAX_MIDI_VLQ_TICK = 0x0FFFFFFFL;

    static final class SyllableRow {
        final int trackIndex;
        final int eventIndex;
        final long originalTick;
        final byte[] originalPayload;
        long tick;
        String displayText;
        boolean textEdited;
        boolean freeText;

        SyllableRow(MidiFixer.PreviewEvent ev) {
            this.trackIndex = ev.trackIndex;
            this.eventIndex = ev.eventIndex;
            this.originalTick = ev.tick;
            this.originalPayload = ev.payload;
            this.tick = ev.tick;
            this.displayText = MidiFixer.renderEventPayload(ev.payload, false);
            this.textEdited = false;
            this.freeText = false;
        }

        SyllableRow(int trackIndex, long tick, String displayText) {
            this(trackIndex, tick, displayText, false);
        }

        SyllableRow(int trackIndex, long tick, String displayText, boolean freeText) {
            this.trackIndex = trackIndex;
            this.eventIndex = -1;
            this.originalTick = tick;
            this.originalPayload = null;
            this.tick = tick;
            this.displayText = displayText;
            this.textEdited = true;
            this.freeText = freeText;
        }

        SyllableRow copyOriginal() {
            SyllableRow c = new SyllableRow(this.trackIndex, this.originalTick,
                    this.originalPayload != null ? MidiFixer.renderEventPayload(this.originalPayload, false) : this.displayText);
            return c;
        }
    }

    private static final class ChannelItem {
        final int channel; // -1 = all channels, 0..15 = MIDI channel 1..16
        final String label;

        ChannelItem(int channel, String label) {
            this.channel = channel;
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private final String midiTitle;
    private final byte[] baseMidiBytes;
    private final SaveCallback saveCallback;
    private final MidiFixer.MidiTimingInfo timingInfo;
    private final List<MidiFixer.PreviewEvent> originalPreviewEvents = new ArrayList<MidiFixer.PreviewEvent>();
    private final Set<Long> originalEventKeys = new LinkedHashSet<Long>();
    private final Set<Long> deletedEventKeys = new LinkedHashSet<Long>();
    private final Set<Long> partiallyDeletedKeys = new LinkedHashSet<Long>();
    private final List<SyllableRow> syllables = new ArrayList<SyllableRow>();
    private List<MidiFixer.MidiNote> activeNotes = new ArrayList<MidiFixer.MidiNote>();
    private int defaultLyricTrackIndex = 0;
    private int defaultLyricMetaType = MidiFixer.META_LYRIC;
    private boolean lyricsReplaced = false;
    private boolean wordBoxBoundariesEdited = false;
    private final List<ImportedChordAnchor> pendingImportedChords = new ArrayList<ImportedChordAnchor>();
    private boolean replaceExistingChordsOnApply = true;
    private File lastTextDir;

    private final JComboBox<ChannelItem> channelCombo = new JComboBox<ChannelItem>();
    private final JCheckBox autoAdvanceCheck = new JCheckBox("Auto-avanza al clic", true);
    private final JCheckBox splitMergeClickCheck = new JCheckBox("Clic su sillaba: Dividi / Unisci", true);
    private final JButton playButton = new JButton("Play");
    private final JButton stopButton = new JButton("Stop");
    private final JLabel statusLabel = new JLabel(" ");

    private final SyllableTableModel tableModel = new SyllableTableModel();
    private final JTable syllableTable = new JTable(tableModel);
    private final PianoRollPanel pianoRoll = new PianoRollPanel();
    private final PianoKeysHeader keysHeader = new PianoKeysHeader();
    private final BarRulerHeader rulerHeader = new BarRulerHeader();
    private JScrollPane tableScroll;
    private JScrollPane rollScroll;

    private int minPitch = 48;
    private int maxPitch = 84;
    private double pixelsPerBeat = 80.0;
    private int selectedSyllableIdx = -1;
    private boolean dirty = false;

    private Sequencer sequencer;
    private Timer playheadTimer;
    private long playheadTick = -1;

    public SyllableNoteEditorDialog(Window owner, String title, byte[] midiBytes,
                                    MidiFixer.Options options, SaveCallback saveCallback) {
        super(owner, "Editor avanzato sillabe / note — " + title, ModalityType.APPLICATION_MODAL);
        this.midiTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : "testo";
        this.baseMidiBytes = midiBytes;
        this.saveCallback = saveCallback;
        this.timingInfo = MidiFixer.extractMidiNotes(midiBytes);

        MidiFixer.PreviewData preview = MidiFixer.buildPreview(midiBytes, options);
        for (int i = 0; i < preview.beforeEvents.size(); i++) {
            MidiFixer.PreviewEvent ev = preview.beforeEvents.get(i);
            if (!ev.chord && !isKaraokeMetadata(ev)) {
                if (originalPreviewEvents.isEmpty()) {
                    defaultLyricTrackIndex = ev.trackIndex;
                    defaultLyricMetaType = ev.metaType;
                }
                originalPreviewEvents.add(ev);
                long key = (((long) ev.trackIndex) << 32) | (ev.eventIndex & 0xFFFFFFFFL);
                originalEventKeys.add(Long.valueOf(key));
                syllables.add(new SyllableRow(ev));
            }
        }
        if (originalPreviewEvents.isEmpty() && options != null) {
            if (options.outputFormat == MidiFixer.OutputLyricFormat.WORDBOX) {
                defaultLyricMetaType = MidiFixer.META_WORDBOX;
            } else if (options.outputFormat == MidiFixer.OutputLyricFormat.TEXT) {
                defaultLyricMetaType = MidiFixer.META_TEXT;
            }
        }

        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        setSize(1120, 680);
        setMinimumSize(new Dimension(860, 520));
        setLocationRelativeTo(owner);

        buildUi();
        populateChannels();
        if (!syllables.isEmpty()) {
            selectSyllable(0, true);
        }
        updateStatus();

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                attemptClose();
            }
        });
    }

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        // Top toolbar
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        top.add(new JLabel("Canale melodia:"));
        channelCombo.addActionListener(e -> {
            refreshActiveNotes();
            pianoRoll.repaint();
            keysHeader.repaint();
            tableModel.fireTableDataChanged();
            updateStatus();
        });
        top.add(channelCombo);

        JButton zoomOutBtn = new JButton("Zoom -");
        zoomOutBtn.addActionListener(e -> setZoom(pixelsPerBeat * 0.75));
        JButton zoomInBtn = new JButton("Zoom +");
        zoomInBtn.addActionListener(e -> setZoom(pixelsPerBeat * 1.33));
        top.add(zoomOutBtn);
        top.add(zoomInBtn);

        playButton.addActionListener(e -> startPlayback());
        stopButton.addActionListener(e -> stopPlayback());
        stopButton.setEnabled(false);
        top.add(playButton);
        top.add(stopButton);

        autoAdvanceCheck.setToolTipText("Dopo aver agganciato una sillaba cliccando su una nota, seleziona automaticamente la sillaba successiva");
        top.add(autoAdvanceCheck);

        JButton importTextBtn = new JButton("Importa testo...");
        importTextBtn.setToolTipText("Importa un file .txt (testo semplice o sillabe separate da '|', con accordi opzionali tra '[...]') agganciando testo e accordi alle note del canale selezionato");
        importTextBtn.addActionListener(e -> importText());
        JButton exportTextBtn = new JButton("Esporta testo...");
        exportTextBtn.setToolTipText("Esporta le sillabe attuali in un file .txt (testo semplice o con separatore '|')");
        exportTextBtn.addActionListener(e -> exportText());

        JPanel topRow2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        JButton addFreeTextBtn = new JButton("+ Testo libero (Ctrl+N)");
        addFreeTextBtn.setToolTipText("Inserisce testo libero (es. inizio o fine brano, o tick libero) non agganciato alle note");
        addFreeTextBtn.addActionListener(e -> promptAddFreeText(-1L));
        JButton toggleFreeTextBtn = new JButton("Testo libero (Ctrl+L)");
        toggleFreeTextBtn.setToolTipText("Evidenzia/contrassegna la riga selezionata come testo libero (ignorato da Auto-aggancia e trascinabile liberamente)");
        toggleFreeTextBtn.addActionListener(e -> toggleSelectedFreeText());
        JButton deleteRowBtn = new JButton("Elimina (Canc)");
        deleteRowBtn.setToolTipText("Elimina la riga/sillaba selezionata");
        deleteRowBtn.addActionListener(e -> deleteSelectedSyllable());
        topRow2.add(addFreeTextBtn);
        topRow2.add(toggleFreeTextBtn);
        topRow2.add(deleteRowBtn);
        splitMergeClickCheck.setToolTipText("Nel Piano Roll: clicca dentro un rettangolo sillaba per dividere la parola in quel punto; clicca sul bordo sinistro / a sinistra del rettangolo per unirlo al precedente (trascina per spostare)");
        topRow2.add(splitMergeClickCheck);
        topRow2.add(importTextBtn);
        topRow2.add(exportTextBtn);

        JPanel topWrapper = new JPanel(new BorderLayout(0, 2));
        topWrapper.add(top, BorderLayout.NORTH);
        topWrapper.add(topRow2, BorderLayout.SOUTH);
        root.add(topWrapper, BorderLayout.NORTH);

        // Left: Syllable table
        syllableTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        syllableTable.setRowHeight(22);
        DefaultTableCellRenderer freeTextRenderer = new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                           boolean hasFocus, int row, int column) {
                Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
                boolean isFree = (row >= 0 && row < syllables.size() && syllables.get(row).freeText);
                if (!isSelected) {
                    if (isFree) {
                        c.setBackground(new Color(218, 245, 230));
                        c.setForeground(new Color(15, 95, 55));
                    } else {
                        c.setBackground(Color.WHITE);
                        c.setForeground(Color.BLACK);
                    }
                }
                if (isFree && column == 3) {
                    setFont(getFont().deriveFont(Font.BOLD));
                }
                return c;
            }
        };
        syllableTable.setDefaultRenderer(Object.class, freeTextRenderer);
        syllableTable.getColumnModel().getColumn(0).setPreferredWidth(38);
        syllableTable.getColumnModel().getColumn(0).setMaxWidth(50);
        syllableTable.getColumnModel().getColumn(1).setPreferredWidth(130);
        syllableTable.getColumnModel().getColumn(2).setPreferredWidth(68);
        syllableTable.getColumnModel().getColumn(3).setPreferredWidth(54);
        syllableTable.getSelectionModel().addListSelectionListener(new ListSelectionListener() {
            @Override
            public void valueChanged(ListSelectionEvent e) {
                if (!e.getValueIsAdjusting()) {
                    int row = syllableTable.getSelectedRow();
                    if (row >= 0 && row < syllables.size() && row != selectedSyllableIdx) {
                        selectedSyllableIdx = row;
                        scrollToTick(syllables.get(row).tick);
                        pianoRoll.repaint();
                        updateStatus();
                    }
                }
            }
        });

        tableScroll = new JScrollPane(syllableTable);
        tableScroll.setBorder(BorderFactory.createTitledBorder("Sillabe (" + syllables.size() + ")"));

        // Right: Piano roll
        rollScroll = new JScrollPane(pianoRoll);
        rollScroll.setRowHeaderView(keysHeader);
        rollScroll.setColumnHeaderView(rulerHeader);
        JPanel corner = new JPanel();
        corner.setBackground(new Color(235, 238, 244));
        rollScroll.setCorner(JScrollPane.UPPER_LEFT_CORNER, corner);
        rollScroll.getHorizontalScrollBar().setUnitIncrement(32);
        rollScroll.getVerticalScrollBar().setUnitIncrement(24);
        rollScroll.setBorder(BorderFactory.createTitledBorder(
                "Piano Roll — Nota: aggancia | Sillaba: clic = dividi/unisci, trascina = sposta (Ctrl = +successivi, Ctrl+Shift = tutti)"));

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, tableScroll, rollScroll);
        split.setDividerLocation(310);
        split.setResizeWeight(0.25);
        root.add(split, BorderLayout.CENTER);

        // Bottom controls
        JPanel bottom = new JPanel(new BorderLayout(6, 4));
        JPanel actionsLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));

        JButton prevNoteBtn = new JButton("Nota prec. (Alt+\u2190)");
        prevNoteBtn.addActionListener(e -> snapSelectedToAdjacentNote(-1));
        JButton nextNoteBtn = new JButton("Nota succ. (Alt+\u2192)");
        nextNoteBtn.addActionListener(e -> snapSelectedToAdjacentNote(1));
        JButton seqSnapBtn = new JButton("Aggancia in sequenza da qui");
        seqSnapBtn.setToolTipText("Assegna questa sillaba e le successive 1-a-1 alle note consecutive del canale");
        seqSnapBtn.addActionListener(e -> snapSequentiallyFromSelected());
        JButton autoSnapBtn = new JButton("Auto-aggancia tutte");
        autoSnapBtn.setToolTipText("Aggancia automaticamente tutte le sillabe alla nota più vicina sul canale selezionato");
        autoSnapBtn.addActionListener(e -> autoSnapAllSyllables());
        JButton resetBtn = new JButton("Ripristina");
        resetBtn.addActionListener(e -> resetAll());

        actionsLeft.add(prevNoteBtn);
        actionsLeft.add(nextNoteBtn);
        actionsLeft.add(seqSnapBtn);
        actionsLeft.add(autoSnapBtn);
        actionsLeft.add(resetBtn);

        JPanel actionsRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
        JButton saveBtn = new JButton("Applica");
        saveBtn.setFont(saveBtn.getFont().deriveFont(Font.BOLD));
        saveBtn.setToolTipText("Applica le modifiche in memoria senza salvare su disco (usa Elabora/Salva per salvare il file)");
        saveBtn.addActionListener(e -> saveChanges());
        JButton closeBtn = new JButton("Chiudi");
        closeBtn.addActionListener(e -> attemptClose());
        actionsRight.add(saveBtn);
        actionsRight.add(closeBtn);

        JPanel btnRow = new JPanel(new BorderLayout());
        btnRow.add(actionsLeft, BorderLayout.WEST);
        btnRow.add(actionsRight, BorderLayout.EAST);

        statusLabel.setForeground(new Color(65, 65, 65));
        statusLabel.setBorder(BorderFactory.createEmptyBorder(2, 4, 0, 4));

        bottom.add(btnRow, BorderLayout.NORTH);
        bottom.add(statusLabel, BorderLayout.SOUTH);
        root.add(bottom, BorderLayout.SOUTH);

        // Keyboard shortcuts: Alt+Left / Alt+Right
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(
                KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, KeyEvent.ALT_DOWN_MASK), "snapPrevNote");
        root.getActionMap().put("snapPrevNote", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                snapSelectedToAdjacentNote(-1);
            }
        });
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(
                KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, KeyEvent.ALT_DOWN_MASK), "snapNextNote");
        root.getActionMap().put("snapNextNote", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                snapSelectedToAdjacentNote(1);
            }
        });
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(
                KeyStroke.getKeyStroke(KeyEvent.VK_L, KeyEvent.CTRL_DOWN_MASK), "toggleFreeText");
        root.getActionMap().put("toggleFreeText", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!syllableTable.isEditing()) {
                    toggleSelectedFreeText();
                }
            }
        });
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(
                KeyStroke.getKeyStroke(KeyEvent.VK_N, KeyEvent.CTRL_DOWN_MASK), "addFreeText");
        root.getActionMap().put("addFreeText", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!syllableTable.isEditing()) {
                    promptAddFreeText(-1L);
                }
            }
        });
        syllableTable.getInputMap(JComponent.WHEN_FOCUSED).put(
                KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "deleteSyllable");
        syllableTable.getActionMap().put("deleteSyllable", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!syllableTable.isEditing()) {
                    deleteSelectedSyllable();
                }
            }
        });

        setContentPane(root);
    }

    private void populateChannels() {
        channelCombo.removeAllItems();
        int bestIdx = -1;
        int bestScore = -1;
        int itemIdx = 0;

        for (int ch = 0; ch < 16; ch++) {
            int cnt = timingInfo.channelNoteCounts[ch];
            if (cnt > 0) {
                String suffix = (ch == 9) ? " [Drums]" : (ch == 3 || ch == 4 ? " [Melodia]" : "");
                channelCombo.addItem(new ChannelItem(ch, "Canale " + (ch + 1) + " (" + cnt + " note)" + suffix));
                // Prefer standard karaoke melody channels (Ch 4 / Ch 5), then most notes on non-drum channels
                int score = cnt;
                if (ch == 9) {
                    score = 1;
                } else if (ch == 3 || ch == 4) {
                    score += 100000;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestIdx = itemIdx;
                }
                itemIdx++;
            }
        }
        channelCombo.addItem(new ChannelItem(-1, "Tutti i canali (" + timingInfo.notes.size() + " note)"));
        if (bestIdx >= 0) {
            channelCombo.setSelectedIndex(bestIdx);
        } else {
            channelCombo.setSelectedIndex(0);
        }
        refreshActiveNotes();
    }

    private void refreshActiveNotes() {
        ChannelItem sel = (ChannelItem) channelCombo.getSelectedItem();
        int ch = (sel != null) ? sel.channel : -1;
        List<MidiFixer.MidiNote> filtered = new ArrayList<MidiFixer.MidiNote>();
        int lo = 127;
        int hi = 0;
        for (int i = 0; i < timingInfo.notes.size(); i++) {
            MidiFixer.MidiNote n = timingInfo.notes.get(i);
            if (ch < 0 || n.channel == ch) {
                filtered.add(n);
                if (n.pitch < lo) {
                    lo = n.pitch;
                }
                if (n.pitch > hi) {
                    hi = n.pitch;
                }
            }
        }
        activeNotes = filtered;
        if (lo <= hi) {
            minPitch = Math.max(0, lo - 3);
            maxPitch = Math.min(127, hi + 3);
        } else {
            minPitch = 48;
            maxPitch = 84;
        }
        updateRollSizes();
    }

    private void setZoom(double newPpb) {
        pixelsPerBeat = Math.max(24.0, Math.min(280.0, newPpb));
        updateRollSizes();
        if (selectedSyllableIdx >= 0 && selectedSyllableIdx < syllables.size()) {
            scrollToTick(syllables.get(selectedSyllableIdx).tick);
        }
    }

    private long getTimelineTicks() {
        long maxT = timingInfo.totalTicks;
        for (int i = 0; i < syllables.size(); i++) {
            if (syllables.get(i).tick > maxT) {
                maxT = syllables.get(i).tick;
            }
        }
        return Math.max(maxT + timingInfo.ppqn * 4L, timingInfo.ppqn * 16L);
    }

    private int tickToX(long tick) {
        return 12 + (int) Math.round((tick / (double) timingInfo.ppqn) * pixelsPerBeat);
    }

    private long xToTick(int x) {
        double beats = Math.max(0.0, (x - 12) / pixelsPerBeat);
        return Math.round(beats * timingInfo.ppqn);
    }

    private int pitchToY(int pitch) {
        return LYRIC_LANE_HEIGHT + (maxPitch - pitch) * ROW_HEIGHT;
    }

    private void updateRollSizes() {
        int width = tickToX(getTimelineTicks()) + 60;
        int height = LYRIC_LANE_HEIGHT + (maxPitch - minPitch + 1) * ROW_HEIGHT + 16;
        pianoRoll.setPreferredSize(new Dimension(width, height));
        keysHeader.setPreferredSize(new Dimension(KEY_WIDTH, height));
        rulerHeader.setPreferredSize(new Dimension(width, RULER_HEIGHT));
        pianoRoll.revalidate();
        keysHeader.revalidate();
        rulerHeader.revalidate();
        pianoRoll.repaint();
        keysHeader.repaint();
        rulerHeader.repaint();
    }

    private void selectSyllable(int idx, boolean scroll) {
        if (idx < 0 || idx >= syllables.size()) {
            return;
        }
        selectedSyllableIdx = idx;
        syllableTable.setRowSelectionInterval(idx, idx);
        syllableTable.scrollRectToVisible(syllableTable.getCellRect(idx, 0, true));
        if (scroll) {
            scrollToTick(syllables.get(idx).tick);
        }
        pianoRoll.repaint();
        updateStatus();
    }

    private void scrollToTick(long tick) {
        if (rollScroll == null) {
            return;
        }
        int x = tickToX(tick);
        Rectangle view = rollScroll.getViewport().getViewRect();
        int targetX = Math.max(0, x - view.width / 3);
        pianoRoll.scrollRectToVisible(new Rectangle(targetX, view.y, view.width, Math.max(1, view.height)));
    }

    static final int DRAG_MODE_SINGLE = 0;
    static final int DRAG_MODE_FOLLOWING = 1;
    static final int DRAG_MODE_ALL = 2;

    static long shiftSyllableTicksFromSnapshot(List<SyllableRow> rows, long[] startTicks,
            int anchorIdx, long targetAnchorTick, int dragMode) {
        if (rows == null || startTicks == null || rows.size() != startTicks.length
                || anchorIdx < 0 || anchorIdx >= rows.size()) {
            return 0L;
        }
        int from = (dragMode == DRAG_MODE_ALL) ? 0 : anchorIdx;
        int to = (dragMode == DRAG_MODE_SINGLE) ? anchorIdx : (rows.size() - 1);
        long minOrig = Long.MAX_VALUE;
        long maxOrig = Long.MIN_VALUE;
        for (int i = from; i <= to; i++) {
            if (startTicks[i] < minOrig) {
                minOrig = startTicks[i];
            }
            if (startTicks[i] > maxOrig) {
                maxOrig = startTicks[i];
            }
        }
        long rawDelta = targetAnchorTick - startTicks[anchorIdx];
        long minDelta = -minOrig;
        long maxDelta = MAX_MIDI_VLQ_TICK - maxOrig;
        long delta = Math.max(minDelta, Math.min(maxDelta, rawDelta));
        for (int i = 0; i < rows.size(); i++) {
            if (i >= from && i <= to) {
                rows.get(i).tick = startTicks[i] + delta;
            } else {
                rows.get(i).tick = startTicks[i];
            }
        }
        return delta;
    }

    private void snapSyllableToTick(int idx, long newTick, boolean allowAutoAdvance) {
        if (idx < 0 || idx >= syllables.size()) {
            return;
        }
        SyllableRow row = syllables.get(idx);
        row.tick = Math.max(0L, newTick);
        dirty = true;
        tableModel.fireTableRowsUpdated(idx, idx);
        pianoRoll.repaint();
        rulerHeader.repaint();
        if (allowAutoAdvance && autoAdvanceCheck.isSelected() && idx + 1 < syllables.size()) {
            int next = idx + 1;
            while (next < syllables.size() && syllables.get(next).freeText) {
                next++;
            }
            if (next < syllables.size()) {
                selectSyllable(next, true);
            } else {
                updateStatus();
            }
        } else {
            updateStatus();
        }
    }

    private void snapSelectedToAdjacentNote(int dir) {
        if (selectedSyllableIdx < 0 || selectedSyllableIdx >= syllables.size() || activeNotes.isEmpty()) {
            return;
        }
        if (syllables.get(selectedSyllableIdx).freeText) {
            statusLabel.setText("Riga contrassegnata come Testo libero: trascinala sul Piano Roll o modifica il Tick (Ctrl+L per riattivare aggancio note).");
            return;
        }
        long curTick = syllables.get(selectedSyllableIdx).tick;
        MidiFixer.MidiNote target = null;
        if (dir > 0) {
            for (int i = 0; i < activeNotes.size(); i++) {
                if (activeNotes.get(i).startTick > curTick) {
                    target = activeNotes.get(i);
                    break;
                }
            }
        } else {
            for (int i = activeNotes.size() - 1; i >= 0; i--) {
                if (activeNotes.get(i).startTick < curTick) {
                    target = activeNotes.get(i);
                    break;
                }
            }
        }
        if (target != null) {
            snapSyllableToTick(selectedSyllableIdx, target.startTick, false);
            scrollToTick(target.startTick);
        }
    }

    private void snapSequentiallyFromSelected() {
        if (selectedSyllableIdx < 0 || selectedSyllableIdx >= syllables.size() || activeNotes.isEmpty()) {
            return;
        }
        // Build distinct sorted note-onset ticks on the selected channel
        List<Long> onsets = collectDistinctNoteOnsets();
        if (onsets.isEmpty()) {
            return;
        }
        long startTick = syllables.get(selectedSyllableIdx).tick;
        int onsetIdx = 0;
        long bestDist = Long.MAX_VALUE;
        for (int i = 0; i < onsets.size(); i++) {
            long d = Math.abs(onsets.get(i).longValue() - startTick);
            if (d < bestDist) {
                bestDist = d;
                onsetIdx = i;
            }
        }
        int snapped = 0;
        for (int s = selectedSyllableIdx; s < syllables.size() && onsetIdx < onsets.size(); s++) {
            SyllableRow r = syllables.get(s);
            if (r.freeText) {
                continue;
            }
            String trimmed = r.displayText.replace("\n", "").trim();
            if (trimmed.isEmpty()) {
                // Keep pure-newline events attached to the previous syllable's tick
                if (s > 0) {
                    r.tick = syllables.get(s - 1).tick;
                }
                continue;
            }
            r.tick = onsets.get(onsetIdx++).longValue();
            snapped++;
        }
        if (snapped > 0) {
            dirty = true;
            tableModel.fireTableDataChanged();
            syllableTable.setRowSelectionInterval(selectedSyllableIdx, selectedSyllableIdx);
            pianoRoll.repaint();
            rulerHeader.repaint();
            updateStatus();
        }
    }

    private void autoSnapAllSyllables() {
        if (syllables.isEmpty() || activeNotes.isEmpty()) {
            return;
        }
        List<Long> onsets = collectDistinctNoteOnsets();
        if (onsets.isEmpty()) {
            return;
        }
        long maxTolerance = timingInfo.ppqn * 2L;
        int snapped = 0;
        for (int s = 0; s < syllables.size(); s++) {
            SyllableRow r = syllables.get(s);
            if (r.freeText) {
                continue;
            }
            if (r.displayText.replace("\n", "").trim().isEmpty()) {
                continue;
            }
            long bestTick = r.tick;
            long bestDist = Long.MAX_VALUE;
            for (int i = 0; i < onsets.size(); i++) {
                long t = onsets.get(i).longValue();
                long d = Math.abs(t - r.tick);
                if (d < bestDist) {
                    bestDist = d;
                    bestTick = t;
                }
            }
            if (bestDist <= maxTolerance && bestTick != r.tick) {
                r.tick = bestTick;
                snapped++;
            }
        }
        if (snapped > 0) {
            dirty = true;
            tableModel.fireTableDataChanged();
            if (selectedSyllableIdx >= 0 && selectedSyllableIdx < syllables.size()) {
                syllableTable.setRowSelectionInterval(selectedSyllableIdx, selectedSyllableIdx);
            }
            pianoRoll.repaint();
            rulerHeader.repaint();
        }
        statusLabel.setText("Auto-aggancio completato: " + snapped + " sillabe allineate alle note del canale.");
    }

    private List<Long> collectDistinctNoteOnsets() {
        List<Long> onsets = new ArrayList<Long>();
        long last = -1L;
        for (int i = 0; i < activeNotes.size(); i++) {
            long t = activeNotes.get(i).startTick;
            if (t != last) {
                onsets.add(Long.valueOf(t));
                last = t;
            }
        }
        return onsets;
    }

    private long getEndOfSongSuggestedTick() {
        long maxT = timingInfo.totalTicks;
        for (int i = 0; i < syllables.size(); i++) {
            if (syllables.get(i).tick > maxT) {
                maxT = syllables.get(i).tick;
            }
        }
        return maxT + Math.max(1L, timingInfo.ppqn);
    }

    private void promptAddFreeText(long suggestedCustomTick) {
        if (!stopActiveCellEdit()) {
            return;
        }
        long customTick;
        if (suggestedCustomTick >= 0) {
            customTick = suggestedCustomTick;
        } else if (playheadTick >= 0) {
            customTick = playheadTick;
        } else if (selectedSyllableIdx >= 0 && selectedSyllableIdx < syllables.size()) {
            customTick = syllables.get(selectedSyllableIdx).tick;
        } else {
            customTick = 0L;
        }
        long endTick = getEndOfSongSuggestedTick();

        JPanel panel = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 4, 4, 4);
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;

        JTextField txtField = new JTextField(28);
        JCheckBox chkNewline = new JCheckBox("Aggiungi a capo (0D) dopo il testo", true);
        JRadioButton rbStart = new JRadioButton("Inizio brano (tick 0)", suggestedCustomTick < 0);
        JRadioButton rbEnd = new JRadioButton("Fine brano (tick " + endTick + ")", false);
        JRadioButton rbCustom = new JRadioButton("Tick libero:", suggestedCustomTick >= 0);
        ButtonGroup bg = new ButtonGroup();
        bg.add(rbStart);
        bg.add(rbEnd);
        bg.add(rbCustom);
        long maxTick = Math.min(MAX_MIDI_VLQ_TICK, Math.max(endTick + timingInfo.ppqn * 32L, 1000000L));
        long initTick = Math.min(maxTick, Math.max(0L, customTick));
        JSpinner spnTick = new JSpinner(new SpinnerNumberModel(
                Long.valueOf(initTick), Long.valueOf(0L),
                Long.valueOf(maxTick),
                Long.valueOf(Math.max(1L, timingInfo.ppqn / 4))));
        spnTick.setEnabled(rbCustom.isSelected());
        rbStart.addActionListener(e -> spnTick.setEnabled(false));
        rbEnd.addActionListener(e -> spnTick.setEnabled(false));
        rbCustom.addActionListener(e -> spnTick.setEnabled(true));

        c.gridx = 0; c.gridy = 0; c.gridwidth = 2; c.weightx = 1.0;
        panel.add(new JLabel("Testo libero (es. titolo, (Strumentale), chiusura):"), c);
        c.gridy = 1;
        panel.add(txtField, c);
        c.gridy = 2;
        panel.add(chkNewline, c);
        c.gridy = 3;
        panel.add(rbStart, c);
        c.gridy = 4;
        panel.add(rbEnd, c);
        c.gridy = 5; c.gridwidth = 1; c.weightx = 0.0;
        panel.add(rbCustom, c);
        c.gridx = 1; c.weightx = 1.0;
        panel.add(spnTick, c);

        int res = JOptionPane.showConfirmDialog(this, panel, "Inserisci testo libero",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (res != JOptionPane.OK_OPTION) {
            return;
        }
        String text = txtField.getText();
        if (text == null || text.isEmpty()) {
            return;
        }
        long tick;
        if (rbStart.isSelected()) {
            tick = 0L;
        } else if (rbEnd.isSelected()) {
            tick = endTick;
        } else {
            tick = Math.max(0L, ((Number) spnTick.getValue()).longValue());
        }
        insertFreeTextRow(text, tick, chkNewline.isSelected());
    }

    int insertFreeTextRow(String text, long tick, boolean appendNewline) {
        if (text == null || text.isEmpty()) {
            return -1;
        }
        String fullText = text.replace("\r\n", "\n").replace('\r', '\n');
        if (appendNewline && !fullText.endsWith("\n")) {
            fullText = fullText + "\n";
        }
        long safeTick = Math.min(MAX_MIDI_VLQ_TICK, Math.max(0L, tick));
        SyllableRow newRow = new SyllableRow(defaultLyricTrackIndex, safeTick, fullText, true);
        int insertIdx = syllables.size();
        for (int i = 0; i < syllables.size(); i++) {
            if (syllables.get(i).tick > safeTick) {
                insertIdx = i;
                break;
            }
        }
        syllables.add(insertIdx, newRow);
        dirty = true;
        if (tableScroll != null) {
            tableScroll.setBorder(BorderFactory.createTitledBorder("Sillabe (" + syllables.size() + ")"));
        }
        tableModel.fireTableDataChanged();
        updateRollSizes();
        selectSyllable(insertIdx, true);
        statusLabel.setText("Inserito testo libero \"" + cleanSingleLine(fullText) + "\" @ tick " + safeTick + ".");
        return insertIdx;
    }

    void toggleSelectedFreeText() {
        if (selectedSyllableIdx < 0 || selectedSyllableIdx >= syllables.size()) {
            return;
        }
        SyllableRow r = syllables.get(selectedSyllableIdx);
        r.freeText = !r.freeText;
        tableModel.fireTableRowsUpdated(selectedSyllableIdx, selectedSyllableIdx);
        pianoRoll.repaint();
        statusLabel.setText(r.freeText
                ? "Riga #" + (selectedSyllableIdx + 1) + " evidenziata come Testo libero (non agganciata alle note)."
                : "Riga #" + (selectedSyllableIdx + 1) + " ripristinata come sillaba agganciabile alle note.");
    }

    void deleteSelectedSyllable() {
        if (!stopActiveCellEdit()) {
            return;
        }
        if (selectedSyllableIdx < 0 || selectedSyllableIdx >= syllables.size()) {
            return;
        }
        int idx = selectedSyllableIdx;
        SyllableRow removed = syllables.remove(idx);
        SyllableRow replacement = syllables.isEmpty() ? null
                : syllables.get(Math.min(idx, syllables.size() - 1));
        reanchorChordsOnRowRemoved(removed, replacement);
        if (!lyricsReplaced && removed.eventIndex >= 0) {
            long key = (((long) removed.trackIndex) << 32) | (removed.eventIndex & 0xFFFFFFFFL);
            boolean hasSibling = false;
            for (int i = 0; i < syllables.size(); i++) {
                SyllableRow other = syllables.get(i);
                if (other.trackIndex == removed.trackIndex && other.eventIndex == removed.eventIndex) {
                    hasSibling = true;
                    break;
                }
            }
            if (hasSibling) {
                partiallyDeletedKeys.add(Long.valueOf(key));
            } else {
                partiallyDeletedKeys.remove(Long.valueOf(key));
                deletedEventKeys.add(Long.valueOf(key));
            }
        }
        dirty = true;
        if (tableScroll != null) {
            tableScroll.setBorder(BorderFactory.createTitledBorder("Sillabe (" + syllables.size() + ")"));
        }
        tableModel.fireTableDataChanged();
        if (syllables.isEmpty()) {
            selectedSyllableIdx = -1;
        } else {
            int next = Math.min(idx, syllables.size() - 1);
            selectSyllable(next, false);
        }
        updateRollSizes();
        updateStatus();
    }

    boolean splitSyllableAt(int index, int charIndex) {
        if (!stopActiveCellEdit()) {
            return false;
        }
        if (index < 0 || index >= syllables.size()) {
            return false;
        }
        SyllableRow r = syllables.get(index);
        if (r.displayText == null || charIndex <= 0 || charIndex >= r.displayText.length()) {
            return false;
        }
        String leftText = r.displayText.substring(0, charIndex);
        String rightText = r.displayText.substring(charIndex);
        long rightTick = computeSplitRightTick(index, r);

        r.displayText = leftText;
        r.textEdited = true;
        SyllableRow rightRow = new SyllableRow(r.trackIndex, rightTick, rightText, r.freeText);
        syllables.add(index + 1, rightRow);
        if (defaultLyricMetaType == MidiFixer.META_WORDBOX) {
            wordBoxBoundariesEdited = true;
        }

        dirty = true;
        if (tableScroll != null) {
            tableScroll.setBorder(BorderFactory.createTitledBorder("Sillabe (" + syllables.size() + ")"));
        }
        tableModel.fireTableDataChanged();
        updateRollSizes();
        selectSyllable(index + 1, false);
        statusLabel.setText("Sillaba #" + (index + 1) + " divisa in \"" + cleanSingleLine(leftText)
                + "\" + \"" + cleanSingleLine(rightText) + "\" (@ tick " + rightTick + ").");
        return true;
    }

    private long computeSplitRightTick(int index, SyllableRow r) {
        long nextSylTick = (index + 1 < syllables.size()) ? syllables.get(index + 1).tick : -1L;
        if (nextSylTick >= 0 && nextSylTick <= r.tick) {
            return r.tick;
        }
        if (!r.freeText) {
            for (int i = 0; i < activeNotes.size(); i++) {
                long nt = activeNotes.get(i).startTick;
                if (nt > r.tick) {
                    if (nextSylTick < 0 || nt < nextSylTick) {
                        return Math.min(MAX_MIDI_VLQ_TICK, nt);
                    }
                    break;
                }
            }
        }
        if (nextSylTick > r.tick) {
            return Math.min(MAX_MIDI_VLQ_TICK, r.tick + Math.max(1L, (nextSylTick - r.tick) / 2L));
        }
        long step = Math.max(1L, timingInfo.ppqn / 4L);
        return Math.min(MAX_MIDI_VLQ_TICK, r.tick + step);
    }

    boolean mergeSyllableWithPrevious(int index) {
        if (!stopActiveCellEdit()) {
            return false;
        }
        if (index <= 0 || index >= syllables.size()) {
            return false;
        }
        SyllableRow prev = syllables.get(index - 1);
        SyllableRow curr = syllables.remove(index);
        reanchorChordsOnRowRemoved(curr, prev);
        String prevBefore = prev.displayText;
        String currText = curr.displayText;
        prev.displayText = prevBefore + currText;
        prev.textEdited = true;
        if (defaultLyricMetaType == MidiFixer.META_WORDBOX) {
            wordBoxBoundariesEdited = true;
        }

        if (!lyricsReplaced && curr.eventIndex >= 0) {
            long key = (((long) curr.trackIndex) << 32) | (curr.eventIndex & 0xFFFFFFFFL);
            boolean hasSibling = false;
            for (int i = 0; i < syllables.size(); i++) {
                SyllableRow other = syllables.get(i);
                if (other.trackIndex == curr.trackIndex && other.eventIndex == curr.eventIndex) {
                    hasSibling = true;
                    break;
                }
            }
            if (hasSibling) {
                partiallyDeletedKeys.add(Long.valueOf(key));
            } else {
                partiallyDeletedKeys.remove(Long.valueOf(key));
                deletedEventKeys.add(Long.valueOf(key));
            }
        }

        dirty = true;
        if (tableScroll != null) {
            tableScroll.setBorder(BorderFactory.createTitledBorder("Sillabe (" + syllables.size() + ")"));
        }
        tableModel.fireTableDataChanged();
        updateRollSizes();
        selectSyllable(index - 1, false);
        statusLabel.setText("Unite \"" + cleanSingleLine(prevBefore) + "\" + \""
                + cleanSingleLine(currText) + "\" -> \"" + cleanSingleLine(prev.displayText) + "\".");
        return true;
    }

    private void resetAll() {
        stopActiveCellEdit();
        syllables.clear();
        for (int i = 0; i < originalPreviewEvents.size(); i++) {
            syllables.add(new SyllableRow(originalPreviewEvents.get(i)));
        }
        lyricsReplaced = false;
        wordBoxBoundariesEdited = false;
        pendingImportedChords.clear();
        replaceExistingChordsOnApply = true;
        deletedEventKeys.clear();
        partiallyDeletedKeys.clear();
        dirty = false;
        if (tableScroll != null) {
            tableScroll.setBorder(BorderFactory.createTitledBorder("Sillabe (" + syllables.size() + ")"));
        }
        tableModel.fireTableDataChanged();
        if (!syllables.isEmpty()) {
            selectedSyllableIdx = Math.min(Math.max(0, selectedSyllableIdx), syllables.size() - 1);
            syllableTable.setRowSelectionInterval(selectedSyllableIdx, selectedSyllableIdx);
        } else {
            selectedSyllableIdx = -1;
        }
        pianoRoll.revalidate();
        pianoRoll.repaint();
        rulerHeader.revalidate();
        rulerHeader.repaint();
        updateStatus();
    }

    private boolean stopActiveCellEdit() {
        if (syllableTable.isEditing()) {
            javax.swing.table.TableCellEditor editor = syllableTable.getCellEditor();
            if (editor != null && !editor.stopCellEditing()) {
                return false;
            }
        }
        return true;
    }

    private void exportText() {
        if (!stopActiveCellEdit()) {
            return;
        }
        if (syllables.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Nessuna sillaba da esportare.", "Esporta testo",
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        Object[] choices = new Object[]{"Con separatore sillabe '|'", "Testo semplice", "Annulla"};
        int mode = JOptionPane.showOptionDialog(
                this,
                "Scegli il formato di esportazione (.txt UTF-8):\n"
                        + "- Con separatore '|': preserva i confini esatti delle sillabe per re-importazione fedele.\n"
                        + "- Testo semplice: leggibile e modificabile liberamente in Blocco Note.",
                "Esporta testo",
                JOptionPane.YES_NO_CANCEL_OPTION,
                JOptionPane.QUESTION_MESSAGE,
                null,
                choices,
                choices[0]);
        if (mode != 0 && mode != 1) {
            return;
        }
        boolean withPipe = (mode == 0);

        File dir = MidiNewlineFixer.getSavedTextDirectory(lastTextDir);
        JFileChooser fc = new JFileChooser(dir);
        fc.setDialogTitle("Esporta testo");
        fc.setFileFilter(new FileNameExtensionFilter("File di testo (*.txt)", "txt"));
        String baseName = midiTitle;
        int dot = baseName.lastIndexOf('.');
        if (dot > 0) {
            baseName = baseName.substring(0, dot);
        }
        fc.setSelectedFile(new File(dir, baseName + ".txt"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File outFile = fc.getSelectedFile();
        if (outFile == null) {
            return;
        }
        MidiNewlineFixer.saveTextDirectory(outFile.getParentFile());
        if (!outFile.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".txt")) {
            outFile = new File(outFile.getParentFile(), outFile.getName() + ".txt");
        }
        if (outFile.exists()) {
            int overwrite = JOptionPane.showConfirmDialog(
                    this,
                    "Il file \"" + outFile.getName() + "\" esiste gia'. Vuoi sovrascriverlo?",
                    "Conferma sovrascrittura",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            if (overwrite != JOptionPane.YES_OPTION) {
                return;
            }
        }
        lastTextDir = outFile.getParentFile();

        List<String> texts = new ArrayList<String>(syllables.size());
        for (int i = 0; i < syllables.size(); i++) {
            texts.add(syllables.get(i).displayText);
        }
        String exported = formatLyricsForExport(texts, withPipe);
        try {
            Files.write(outFile.toPath(), exported.getBytes(StandardCharsets.UTF_8));
            statusLabel.setText("Testo esportato in: " + outFile.getAbsolutePath());
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this,
                    "Errore durante l'esportazione: " + ex.getMessage(),
                    "Esporta testo", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void importText() {
        if (!stopActiveCellEdit()) {
            return;
        }
        JFileChooser fc = new JFileChooser(MidiNewlineFixer.getSavedTextDirectory(lastTextDir));
        fc.setDialogTitle("Importa testo");
        fc.setFileFilter(new FileNameExtensionFilter("File di testo (*.txt)", "txt"));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File inFile = fc.getSelectedFile();
        if (inFile == null) {
            return;
        }
        lastTextDir = inFile.getParentFile();
        MidiNewlineFixer.saveTextDirectory(lastTextDir);

        String rawText;
        try {
            byte[] rawBytes = Files.readAllBytes(inFile.toPath());
            rawText = decodeTextFile(rawBytes);
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this,
                    "Errore lettura file: " + ex.getMessage(),
                    "Importa testo", JOptionPane.ERROR_MESSAGE);
            return;
        }

        ImportedLyricsAndChords parsed = parseImportedLyricsAndChords(rawText);
        List<String> tokens = parsed.syllables;
        List<ImportedChord> parsedChords = parsed.chords;
        if (tokens.isEmpty() && parsedChords.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Il file di testo selezionato e' vuoto.",
                    "Importa testo", JOptionPane.WARNING_MESSAGE);
            return;
        }

        // Validate MIDI encoding before replacing syllables
        for (int i = 0; i < tokens.size(); i++) {
            try {
                MidiFixer.encodeEditedText(tokens.get(i));
            } catch (IllegalArgumentException ex) {
                JOptionPane.showMessageDialog(this,
                        "Carattere non supportato nella sillaba #" + (i + 1) + ": " + tokens.get(i),
                        "Errore codifica", JOptionPane.ERROR_MESSAGE);
                return;
            }
        }

        boolean mapToNotes = syllables.isEmpty();
        if (!tokens.isEmpty() && !syllables.isEmpty() && tokens.size() != syllables.size() && !activeNotes.isEmpty()) {
            Object[] opts = new Object[]{"Aggancia alle note del canale", "Mantieni tick esistenti", "Annulla"};
            String chordInfo = parsedChords.isEmpty() ? "" : (" e " + parsedChords.size() + " accordi tra [...]");
            int choice = JOptionPane.showOptionDialog(
                    this,
                    "Il file importato contiene " + tokens.size() + " sillabe" + chordInfo
                            + " (nel MIDI ci sono " + syllables.size() + " sillabe).\nCome vuoi posizionarle?",
                    "Importa testo",
                    JOptionPane.YES_NO_CANCEL_OPTION,
                    JOptionPane.QUESTION_MESSAGE,
                    null,
                    opts,
                    opts[0]);
            if (choice != 0 && choice != 1) {
                return;
            }
            mapToNotes = (choice == 0);
        }

        boolean importChords = !parsedChords.isEmpty();
        boolean replaceChords = true;
        if (importChords) {
            int existingChordsCount = countExistingChordsInMidi(baseMidiBytes);
            if (existingChordsCount > 0) {
                Object[] cOpts = new Object[]{"Sostituisci accordi", "Aggiungi agli esistenti", "Solo testo (ignora accordi)"};
                int cChoice = JOptionPane.showOptionDialog(
                        this,
                        "Il file importato contiene " + parsedChords.size() + " accordi tra [...], ma il MIDI ha gia' "
                                + existingChordsCount + " accordi.\nCome vuoi procedere con gli accordi?",
                        "Importa accordi",
                        JOptionPane.YES_NO_CANCEL_OPTION,
                        JOptionPane.QUESTION_MESSAGE,
                        null,
                        cOpts,
                        cOpts[0]);
                if (cChoice == JOptionPane.CLOSED_OPTION) {
                    return;
                }
                if (cChoice == 2) {
                    importChords = false;
                } else {
                    replaceChords = (cChoice == 0);
                }
            }
        }

        List<Long> targetTicks = computeImportedTicks(tokens.size(), mapToNotes);
        if (!tokens.isEmpty()) {
            List<Integer> prevTracks = new ArrayList<Integer>(syllables.size());
            if (!mapToNotes) {
                for (int i = 0; i < syllables.size(); i++) {
                    prevTracks.add(Integer.valueOf(syllables.get(i).trackIndex));
                }
            }
            syllables.clear();
            for (int i = 0; i < tokens.size(); i++) {
                int trk = (!mapToNotes && i < prevTracks.size())
                        ? prevTracks.get(i).intValue() : defaultLyricTrackIndex;
                syllables.add(new SyllableRow(trk, targetTicks.get(i).longValue(), tokens.get(i)));
            }
            lyricsReplaced = true;
            deletedEventKeys.clear();
            partiallyDeletedKeys.clear();
        }

        pendingImportedChords.clear();
        replaceExistingChordsOnApply = replaceChords;
        if (importChords) {
            int totalIntro = 0;
            for (int i = 0; i < parsedChords.size(); i++) {
                if (parsedChords.get(i).syllableIndex < 0) {
                    totalIntro++;
                }
            }
            List<ChordAtTick> resolvedInitial = resolveImportedChordTicks(
                    parsedChords, targetTicks, Math.max(1, timingInfo.ppqn));
            int introSeen = 0;
            boolean chordOnlyImport = tokens.isEmpty();
            for (int i = 0; i < parsedChords.size(); i++) {
                ImportedChord ic = parsedChords.get(i);
                long fallback = (i < resolvedInitial.size()) ? resolvedInitial.get(i).tick : 0L;
                if (chordOnlyImport) {
                    pendingImportedChords.add(new ImportedChordAnchor(
                            ic.chord, null, null, 0.0, -1, 0, fallback));
                } else if (ic.syllableIndex < 0) {
                    pendingImportedChords.add(new ImportedChordAnchor(
                            ic.chord, null, null, 0.0, introSeen, totalIntro, fallback));
                    introSeen++;
                } else {
                    SyllableRow anchor = (ic.syllableIndex < syllables.size())
                            ? syllables.get(ic.syllableIndex) : null;
                    SyllableRow next = (ic.syllableIndex + 1 < syllables.size())
                            ? syllables.get(ic.syllableIndex + 1) : null;
                    pendingImportedChords.add(new ImportedChordAnchor(
                            ic.chord, anchor, next, ic.positionOffset, -1, 0, fallback));
                }
            }
        }

        dirty = true;
        if (tableScroll != null) {
            tableScroll.setBorder(BorderFactory.createTitledBorder("Sillabe (" + syllables.size() + ")"));
        }
        tableModel.fireTableDataChanged();
        if (!syllables.isEmpty()) {
            selectSyllable(0, true);
        }
        pianoRoll.revalidate();
        pianoRoll.repaint();
        rulerHeader.revalidate();
        rulerHeader.repaint();
        String chordSummary = importChords ? (" e " + pendingImportedChords.size() + " accordi") : "";
        statusLabel.setText("Importate " + tokens.size() + " sillabe" + chordSummary + " da " + inFile.getName()
                + " (clicca 'Applica' per applicare in memoria).");
    }

    private List<Long> computeImportedTicks(int count, boolean mapToNotes) {
        List<Long> out = new ArrayList<Long>(count);
        List<Long> noteOnsets = new ArrayList<Long>();
        for (int i = 0; i < activeNotes.size(); i++) {
            long st = activeNotes.get(i).startTick;
            if (noteOnsets.isEmpty() || noteOnsets.get(noteOnsets.size() - 1).longValue() != st) {
                noteOnsets.add(Long.valueOf(st));
            }
        }
        long step = Math.max(1L, timingInfo.ppqn);
        long lastTick = 0L;
        for (int i = 0; i < count; i++) {
            long t;
            if (mapToNotes) {
                if (i < noteOnsets.size()) {
                    t = noteOnsets.get(i).longValue();
                } else {
                    t = (i == 0) ? 0L : (lastTick + step);
                }
            } else {
                if (i < syllables.size()) {
                    t = syllables.get(i).tick;
                } else if (i < noteOnsets.size() && noteOnsets.get(i).longValue() >= lastTick) {
                    t = noteOnsets.get(i).longValue();
                } else {
                    t = (i == 0) ? 0L : (lastTick + step);
                }
            }
            out.add(Long.valueOf(t));
            lastTick = t;
        }
        return out;
    }

    private static String decodeTextFile(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return "";
        }
        try {
            java.nio.charset.CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            String s = dec.decode(java.nio.ByteBuffer.wrap(raw)).toString();
            return s.startsWith("\uFEFF") ? s.substring(1) : s;
        } catch (Exception ex) {
            Charset cp1252 = Charset.isSupported("windows-1252")
                    ? Charset.forName("windows-1252") : StandardCharsets.ISO_8859_1;
            return new String(raw, cp1252);
        }
    }

    public static boolean isKaraokeMetadata(MidiFixer.PreviewEvent ev) {
        if (ev == null || ev.metaType != MidiFixer.META_TEXT || ev.payload == null || ev.payload.length < 2) {
            return false;
        }
        String text = MidiFixer.renderEventPayload(ev.payload, false).trim();
        return text.length() >= 2 && text.charAt(0) == '@' && Character.isLetter(text.charAt(1));
    }

    public static String formatLyricsForExport(List<String> syllableTexts, boolean withPipeSeparator) {
        if (syllableTexts == null || syllableTexts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean atLineStart = true;
        boolean emittedPipe = false;
        for (int i = 0; i < syllableTexts.size(); i++) {
            String t = syllableTexts.get(i);
            if (t == null || t.isEmpty()) {
                continue;
            }
            String norm = t.replace("\r\n", "\n").replace('\r', '\n');
            if (!withPipeSeparator) {
                sb.append(norm);
                continue;
            }
            String safe = norm.replace("\\", "\\\\").replace("|", "\\|").replace("[", "\\[");
            if (safe.startsWith("\n")) {
                sb.append(safe);
                atLineStart = safe.endsWith("\n");
            } else {
                if (!atLineStart) {
                    sb.append('|');
                    emittedPipe = true;
                }
                sb.append(safe);
                atLineStart = safe.endsWith("\n");
            }
        }
        if (withPipeSeparator && !emittedPipe && sb.length() > 0) {
            sb.append('|');
        }
        return sb.toString();
    }

    private static boolean hasUnescapedPipe(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                if (next == '\\' || next == '|') {
                    i++;
                }
            } else if (c == '|') {
                return true;
            }
        }
        return false;
    }

    private static List<String> splitRawPipeParts(String line) {
        List<String> parts = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                char next = line.charAt(i + 1);
                if (next == '|' || next == '\\' || next == '[') {
                    cur.append(c).append(next);
                    i++;
                    continue;
                }
            }
            if (c == '|') {
                if (cur.length() > 0) {
                    parts.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) {
            parts.add(cur.toString());
        }
        return parts;
    }

    public static final class ImportedChord {
        public final String chord;
        public final int syllableIndex;
        public final double positionOffset;

        public ImportedChord(String chord, int syllableIndex, double positionOffset) {
            this.chord = chord;
            this.syllableIndex = syllableIndex;
            this.positionOffset = positionOffset;
        }
    }

    public static final class ImportedLyricsAndChords {
        public final List<String> syllables;
        public final List<ImportedChord> chords;

        public ImportedLyricsAndChords(List<String> syllables, List<ImportedChord> chords) {
            this.syllables = syllables;
            this.chords = chords;
        }
    }

    public static final class ChordAtTick {
        public final String chord;
        public final long tick;

        public ChordAtTick(String chord, long tick) {
            this.chord = chord;
            this.tick = tick;
        }
    }

    private static final class ImportedChordAnchor {
        final String chord;
        SyllableRow anchorRow;
        SyllableRow nextRow;
        final double offset;
        final int introIndex;
        final int introCount;
        long fallbackTick;

        ImportedChordAnchor(String chord, SyllableRow anchorRow, SyllableRow nextRow,
                            double offset, int introIndex, int introCount, long fallbackTick) {
            this.chord = chord;
            this.anchorRow = anchorRow;
            this.nextRow = nextRow;
            this.offset = offset;
            this.introIndex = introIndex;
            this.introCount = introCount;
            this.fallbackTick = fallbackTick;
        }
    }

    private void reanchorChordsOnRowRemoved(SyllableRow removed, SyllableRow replacement) {
        if (pendingImportedChords.isEmpty() || removed == null) {
            return;
        }
        for (int i = 0; i < pendingImportedChords.size(); i++) {
            ImportedChordAnchor a = pendingImportedChords.get(i);
            if (a.anchorRow == removed) {
                a.fallbackTick = removed.tick;
                a.anchorRow = replacement;
            }
            if (a.nextRow == removed) {
                a.nextRow = (replacement != null && replacement != a.anchorRow) ? replacement : null;
            }
        }
    }

    private static final class PendingChordPos {
        final String chord;
        final int charOffset;

        PendingChordPos(String chord, int charOffset) {
            this.chord = chord;
            this.charOffset = charOffset;
        }
    }

    static boolean isBracketChord(String inner) {
        if (inner == null) {
            return false;
        }
        String trimmed = inner.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (MidiEditorModel.isNoChordSymbol(trimmed)) {
            return true;
        }
        byte[] bytes = ("[" + trimmed + "]").getBytes(StandardCharsets.ISO_8859_1);
        return MidiFixer.isChordEvent(null, MidiFixer.META_TEXT, bytes, false);
    }

    private static int findMatchingChordBracket(String line, int openIdx) {
        if (openIdx < 0 || openIdx >= line.length() || line.charAt(openIdx) != '[') {
            return -1;
        }
        int closeIdx = line.indexOf(']', openIdx + 1);
        if (closeIdx <= openIdx + 1) {
            return -1;
        }
        String inner = line.substring(openIdx + 1, closeIdx);
        return isBracketChord(inner) ? closeIdx : -1;
    }

    private static boolean hasMoreLyricTextOnLine(String line, int fromIdx) {
        int len = line.length();
        int p = fromIdx;
        while (p < len) {
            char c = line.charAt(p);
            if (Character.isWhitespace(c)) {
                p++;
                continue;
            }
            if (c == '[') {
                int close = findMatchingChordBracket(line, p);
                if (close > p) {
                    p = close + 1;
                    continue;
                }
            }
            return true;
        }
        return false;
    }

    private static void flushGapChords(List<ImportedChord> out, List<String> gapChords,
                                       int prevSyllableIdx, boolean hasNextSyllable) {
        if (gapChords.isEmpty()) {
            return;
        }
        int n = gapChords.size();
        if (prevSyllableIdx < 0) {
            for (int i = 0; i < n; i++) {
                out.add(new ImportedChord(gapChords.get(i), -1, 0.0));
            }
        } else if (hasNextSyllable) {
            double floor = 0.0;
            for (int i = out.size() - 1; i >= 0; i--) {
                ImportedChord prev = out.get(i);
                if (prev.syllableIndex == prevSyllableIdx && prev.positionOffset > floor && prev.positionOffset < 1.0) {
                    floor = prev.positionOffset;
                }
            }
            for (int i = 0; i < n; i++) {
                double frac = floor + (1.0 - floor) * ((double) (i + 1) / (double) (n + 1));
                out.add(new ImportedChord(gapChords.get(i), prevSyllableIdx, frac));
            }
        } else {
            for (int i = 0; i < n; i++) {
                out.add(new ImportedChord(gapChords.get(i), prevSyllableIdx, (double) (i + 1)));
            }
        }
        gapChords.clear();
    }

    private static void attachLeadingChords(List<ImportedChord> out, List<String> leadingChords, int targetSylIdx) {
        if (leadingChords.isEmpty()) {
            return;
        }
        int n = leadingChords.size();
        if (n > 1) {
            List<String> earlier = new ArrayList<String>(leadingChords.subList(0, n - 1));
            flushGapChords(out, earlier, targetSylIdx - 1, true);
        }
        out.add(new ImportedChord(leadingChords.get(n - 1), targetSylIdx, 0.0));
        leadingChords.clear();
    }

    public static ImportedLyricsAndChords parseImportedLyricsAndChords(String rawText) {
        List<String> tokens = new ArrayList<String>();
        List<ImportedChord> chords = new ArrayList<ImportedChord>();
        if (rawText == null || rawText.isEmpty()) {
            return new ImportedLyricsAndChords(tokens, chords);
        }
        String norm = rawText.replace("\r\n", "\n").replace('\r', '\n');
        boolean usePipe = hasUnescapedPipe(norm);
        String[] lines = norm.split("\n", -1);
        boolean firstLine = true;
        List<String> pendingGapChords = new ArrayList<String>();
        int gapPrevSyllableIdx = -1;

        for (int li = 0; li < lines.length; li++) {
            String line = lines[li];
            if (line.trim().isEmpty()) {
                continue;
            }
            if (usePipe) {
                List<String> rawParts = splitRawPipeParts(line);
                List<String> lineTokens = new ArrayList<String>();
                List<List<String>> partLeading = new ArrayList<List<String>>();
                List<List<PendingChordPos>> partMid = new ArrayList<List<PendingChordPos>>();
                List<String> carryToNextPart = new ArrayList<String>();

                for (int pi = 0; pi < rawParts.size(); pi++) {
                    String part = rawParts.get(pi);
                    StringBuilder clean = new StringBuilder();
                    List<String> lead = new ArrayList<String>(carryToNextPart);
                    carryToNextPart.clear();
                    List<PendingChordPos> mid = new ArrayList<PendingChordPos>();
                    boolean seenNonWs = false;
                    boolean justReadChordInPart = false;
                    for (int k = 0; k < part.length(); k++) {
                        char chAt = part.charAt(k);
                        if (chAt == '\\' && k + 1 < part.length()) {
                            char next = part.charAt(k + 1);
                            if (next == '|' || next == '\\' || next == '[') {
                                seenNonWs = true;
                                justReadChordInPart = false;
                                clean.append(next);
                                k++;
                                continue;
                            }
                        }
                        if (chAt == '[') {
                            int close = findMatchingChordBracket(part, k);
                            if (close > k) {
                                String ch = part.substring(k + 1, close).trim();
                                if (!seenNonWs) {
                                    lead.add(ch);
                                    // Drop whitespace that only separated chord markers before the syllable
                                    clean.setLength(0);
                                    justReadChordInPart = true;
                                } else if (!hasMoreLyricTextOnLine(part, close + 1)) {
                                    // Chord at the very end of this pipe part (e.g. "las[C]|su" or "blu [G7]")
                                    carryToNextPart.add(ch);
                                } else {
                                    mid.add(new PendingChordPos(ch, clean.length()));
                                }
                                k = close;
                                continue;
                            }
                        }
                        if (!Character.isWhitespace(chAt)) {
                            seenNonWs = true;
                            justReadChordInPart = false;
                        } else if (!seenNonWs && justReadChordInPart) {
                            // Ignore space immediately after a leading [Chord] within this part
                            continue;
                        }
                        clean.append(chAt);
                    }
                    String tokenText = clean.toString();
                    if (!seenNonWs && !lead.isEmpty()) {
                        // Pipe part contained only chords (e.g. "[C] [Am]" or "[C]|Nel")
                        carryToNextPart.addAll(0, lead);
                    } else if (tokenText.length() > 0) {
                        // Strip trailing spaces that only preceded a trailing chord at end of line
                        if (!carryToNextPart.isEmpty() && pi == rawParts.size() - 1) {
                            int end = tokenText.length();
                            while (end > 0 && Character.isWhitespace(tokenText.charAt(end - 1))) {
                                end--;
                            }
                            tokenText = tokenText.substring(0, end);
                        }
                        lineTokens.add(tokenText);
                        partLeading.add(lead);
                        partMid.add(mid);
                    } else if (!lead.isEmpty()) {
                        carryToNextPart.addAll(0, lead);
                    }
                }

                if (lineTokens.isEmpty()) {
                    if (!carryToNextPart.isEmpty()) {
                        if (pendingGapChords.isEmpty()) {
                            gapPrevSyllableIdx = tokens.size() - 1;
                        }
                        pendingGapChords.addAll(carryToNextPart);
                    }
                    continue;
                }
                if (!pendingGapChords.isEmpty()) {
                    flushGapChords(chords, pendingGapChords, gapPrevSyllableIdx, true);
                }
                if (!firstLine) {
                    lineTokens.set(0, "\n" + lineTokens.get(0));
                }
                int baseIdx = tokens.size();
                tokens.addAll(lineTokens);
                for (int pi = 0; pi < lineTokens.size(); pi++) {
                    int sylIdx = baseIdx + pi;
                    attachLeadingChords(chords, partLeading.get(pi), sylIdx);
                    List<PendingChordPos> mid = partMid.get(pi);
                    int sylLen = lineTokens.get(pi).trim().length();
                    for (int mi = 0; mi < mid.size(); mi++) {
                        PendingChordPos cp = mid.get(mi);
                        double frac = (sylLen > 0)
                                ? Math.min(0.95, Math.max(0.05, (double) cp.charOffset / (double) sylLen))
                                : 0.5;
                        chords.add(new ImportedChord(cp.chord, sylIdx, frac));
                    }
                }
                if (!carryToNextPart.isEmpty()) {
                    gapPrevSyllableIdx = tokens.size() - 1;
                    pendingGapChords.addAll(carryToNextPart);
                }
                firstLine = false;
                continue;
            }

            // Plain text mode: space-separated words with optional '[Chord]' markers
            int len = line.length();
            int p = 0;
            boolean emittedOnThisLine = false;
            List<String> leadingChords = new ArrayList<String>();

            while (p < len) {
                while (p < len && Character.isWhitespace(line.charAt(p))) {
                    p++;
                }
                if (p >= len) {
                    break;
                }
                if (line.charAt(p) == '[') {
                    int close = findMatchingChordBracket(line, p);
                    if (close > p) {
                        leadingChords.add(line.substring(p + 1, close).trim());
                        p = close + 1;
                        continue;
                    }
                }

                // Read one word up to whitespace
                StringBuilder sylBuf = new StringBuilder();
                List<PendingChordPos> midChords = new ArrayList<PendingChordPos>();
                List<String> nextLeading = new ArrayList<String>();

                while (p < len) {
                    char c = line.charAt(p);
                    if (Character.isWhitespace(c)) {
                        break;
                    }
                    if (c == '[') {
                        int close = findMatchingChordBracket(line, p);
                        if (close > p) {
                            String ch = line.substring(p + 1, close).trim();
                            int after = close + 1;
                            if (after >= len || Character.isWhitespace(line.charAt(after))) {
                                if (!hasMoreLyricTextOnLine(line, after)) {
                                    nextLeading.add(ch);
                                    p = after;
                                    break;
                                }
                                midChords.add(new PendingChordPos(ch, sylBuf.length()));
                                p = after;
                                continue;
                            } else {
                                midChords.add(new PendingChordPos(ch, sylBuf.length()));
                                p = after;
                                continue;
                            }
                        }
                    }
                    sylBuf.append(c);
                    p++;
                }

                if (sylBuf.length() == 0) {
                    leadingChords.addAll(nextLeading);
                    continue;
                }

                if (!pendingGapChords.isEmpty()) {
                    flushGapChords(chords, pendingGapChords, gapPrevSyllableIdx, true);
                }

                int rawLen = sylBuf.length();
                boolean addTrailingSpace = false;
                int wsStart = p;
                while (p < len && Character.isWhitespace(line.charAt(p))) {
                    p++;
                }
                if (p > wsStart && hasMoreLyricTextOnLine(line, p)) {
                    addTrailingSpace = true;
                }

                String tok = sylBuf.toString() + (addTrailingSpace ? " " : "");
                if (!emittedOnThisLine && !firstLine) {
                    tok = "\n" + tok;
                }
                int sylIdx = tokens.size();
                tokens.add(tok);
                emittedOnThisLine = true;

                attachLeadingChords(chords, leadingChords, sylIdx);
                for (int mi = 0; mi < midChords.size(); mi++) {
                    PendingChordPos cp = midChords.get(mi);
                    double frac = (rawLen > 0)
                            ? Math.min(0.95, Math.max(0.05, (double) cp.charOffset / (double) rawLen))
                            : 0.5;
                    chords.add(new ImportedChord(cp.chord, sylIdx, frac));
                }
                if (!nextLeading.isEmpty()) {
                    leadingChords.addAll(nextLeading);
                }
            }

            if (!leadingChords.isEmpty()) {
                if (pendingGapChords.isEmpty()) {
                    gapPrevSyllableIdx = tokens.size() - 1;
                }
                pendingGapChords.addAll(leadingChords);
                leadingChords.clear();
            }
            if (emittedOnThisLine) {
                firstLine = false;
            }
        }

        if (!pendingGapChords.isEmpty()) {
            flushGapChords(chords, pendingGapChords, gapPrevSyllableIdx, false);
        }

        return new ImportedLyricsAndChords(tokens, chords);
    }

    public static List<String> parseImportedLyrics(String rawText) {
        return parseImportedLyricsAndChords(rawText).syllables;
    }

    public static List<ChordAtTick> resolveImportedChordTicks(
            List<ImportedChord> importedChords, List<Long> syllableTicks, int ppqn) {
        List<ChordAtTick> result = new ArrayList<ChordAtTick>();
        if (importedChords == null || importedChords.isEmpty()) {
            return result;
        }
        int safePpqn = Math.max(1, ppqn);
        int totalIntro = 0;
        for (int i = 0; i < importedChords.size(); i++) {
            if (importedChords.get(i).syllableIndex < 0) {
                totalIntro++;
            }
        }
        int introSeen = 0;
        for (int i = 0; i < importedChords.size(); i++) {
            ImportedChord ic = importedChords.get(i);
            long tick;
            if (syllableTicks == null || syllableTicks.isEmpty()) {
                tick = (long) i * safePpqn * 4L;
            } else if (ic.syllableIndex < 0) {
                long firstTick = syllableTicks.get(0).longValue();
                tick = (firstTick > 0L && totalIntro > 0)
                        ? Math.round((double) introSeen * (double) firstTick / (double) totalIntro)
                        : 0L;
                introSeen++;
            } else {
                int idx = Math.min(ic.syllableIndex, syllableTicks.size() - 1);
                long t0 = syllableTicks.get(idx).longValue();
                if (ic.positionOffset <= 0.0) {
                    tick = t0;
                } else if (ic.positionOffset < 1.0 && idx + 1 < syllableTicks.size()) {
                    long t1 = syllableTicks.get(idx + 1).longValue();
                    tick = t0 + Math.round(ic.positionOffset * (double) Math.max(0L, t1 - t0));
                } else {
                    tick = t0 + Math.round(ic.positionOffset * (double) safePpqn);
                }
            }
            if (tick < 0L) {
                tick = 0L;
            } else if (tick > MAX_MIDI_VLQ_TICK) {
                tick = MAX_MIDI_VLQ_TICK;
            }
            result.add(new ChordAtTick(ic.chord, tick));
        }
        return result;
    }

    public static byte[] applyImportedChordsToMidi(
            byte[] midiBytes, List<ChordAtTick> chords, MidiEditorModel.ChordFormat preferredFormat,
            int defaultTrackIndex, boolean replaceExisting) {
        return applyImportedChordsToMidi(midiBytes, chords, preferredFormat, defaultTrackIndex, replaceExisting, null);
    }

    public static byte[] applyImportedChordsToMidi(
            byte[] midiBytes, List<ChordAtTick> chords, MidiEditorModel.ChordFormat preferredFormat,
            int defaultTrackIndex, boolean replaceExisting, byte[] originalMidiForChordRemoval) {
        if (midiBytes == null || chords == null || chords.isEmpty()) {
            return midiBytes;
        }
        try {
            MidiEditorModel model = MidiEditorModel.parse(midiBytes);
            MidiEditorModel.ChordFormat fmt = preferredFormat;
            int targetTrack = Math.max(0, Math.min(model.getTrackCount() - 1, defaultTrackIndex));

            if (originalMidiForChordRemoval != null) {
                MidiEditorModel origModel = MidiEditorModel.parse(originalMidiForChordRemoval);
                List<MidiEditorModel.MidiEventItem> origChords = origModel.getChordEvents();
                if (!origChords.isEmpty()) {
                    if (fmt == null) {
                        fmt = MidiEditorModel.getChordFormat(origChords.get(0));
                    }
                    targetTrack = Math.max(0, Math.min(model.getTrackCount() - 1, origChords.get(0).trackIndex));
                    if (replaceExisting) {
                        // Remove only chords that existed in the original MIDI, never newly imported lyrics
                        List<MidiEditorModel.MidiEventItem> remainingOrig =
                                new ArrayList<MidiEditorModel.MidiEventItem>(origChords);
                        List<MidiEditorModel.MidiEventItem> curChords = model.getChordEvents();
                        for (int i = 0; i < curChords.size() && !remainingOrig.isEmpty(); i++) {
                            MidiEditorModel.MidiEventItem cur = curChords.get(i);
                            for (int j = 0; j < remainingOrig.size(); j++) {
                                MidiEditorModel.MidiEventItem orig = remainingOrig.get(j);
                                if (cur.trackIndex == orig.trackIndex
                                        && cur.tick == orig.tick
                                        && cur.status == orig.status
                                        && cur.metaType == orig.metaType
                                        && java.util.Arrays.equals(cur.payload, orig.payload)) {
                                    model.removeEvent(cur);
                                    remainingOrig.remove(j);
                                    break;
                                }
                            }
                        }
                    }
                }
            } else {
                List<MidiEditorModel.MidiEventItem> existing = model.getChordEvents();
                if (!existing.isEmpty()) {
                    if (fmt == null) {
                        fmt = MidiEditorModel.getChordFormat(existing.get(0));
                    }
                    targetTrack = existing.get(0).trackIndex;
                    if (replaceExisting) {
                        for (int i = 0; i < existing.size(); i++) {
                            model.removeEvent(existing.get(i));
                        }
                    }
                }
            }
            if (fmt == null) {
                fmt = MidiEditorModel.ChordFormat.TEXT_META;
            }
            for (int i = 0; i < chords.size(); i++) {
                ChordAtTick c = chords.get(i);
                model.addChordEvent(targetTrack, c.tick, c.chord, fmt);
            }
            return model.toFileBytes();
        } catch (Exception ex) {
            return midiBytes;
        }
    }

    private static int countExistingChordsInMidi(byte[] midiBytes) {
        if (midiBytes == null) {
            return 0;
        }
        try {
            return MidiEditorModel.parse(midiBytes).getChordEvents().size();
        } catch (Exception ex) {
            return 0;
        }
    }

    private long resolveAnchorTick(ImportedChordAnchor a) {
        long tick;
        if (a.introCount > 0) {
            long firstTick = syllables.isEmpty() ? a.fallbackTick : syllables.get(0).tick;
            tick = (firstTick > 0L)
                    ? Math.round((double) a.introIndex * (double) firstTick / (double) a.introCount)
                    : 0L;
        } else if (a.anchorRow == null) {
            tick = a.fallbackTick;
        } else if (a.offset <= 0.0) {
            tick = a.anchorRow.tick;
        } else if (a.offset < 1.0 && a.nextRow != null) {
            long t0 = a.anchorRow.tick;
            long t1 = a.nextRow.tick;
            tick = t0 + Math.round(a.offset * (double) Math.max(0L, t1 - t0));
        } else {
            tick = a.anchorRow.tick + Math.round(a.offset * (double) Math.max(1, timingInfo.ppqn));
        }
        if (tick < 0L) {
            return 0L;
        }
        return Math.min(MAX_MIDI_VLQ_TICK, tick);
    }

    private List<ChordAtTick> resolvePendingChords() {
        List<ChordAtTick> out = new ArrayList<ChordAtTick>(pendingImportedChords.size());
        for (int i = 0; i < pendingImportedChords.size(); i++) {
            ImportedChordAnchor a = pendingImportedChords.get(i);
            out.add(new ChordAtTick(a.chord, resolveAnchorTick(a)));
        }
        return out;
    }

    private byte[] buildUpdatedMidiBytes(boolean showEncodingError) {
        byte[] midiWithLyrics = buildUpdatedLyricsOnlyBytes(showEncodingError);
        if (midiWithLyrics == null) {
            return null;
        }
        if (pendingImportedChords.isEmpty()) {
            return midiWithLyrics;
        }
        MidiEditorModel.ChordFormat prefFmt = (defaultLyricMetaType == MidiFixer.META_WORDBOX)
                ? MidiEditorModel.ChordFormat.WORDBOX_SYSEX
                : null;
        return applyImportedChordsToMidi(
                midiWithLyrics,
                resolvePendingChords(),
                prefFmt,
                defaultLyricTrackIndex,
                replaceExistingChordsOnApply,
                baseMidiBytes);
    }

    private byte[] buildUpdatedLyricsOnlyBytes(boolean showEncodingError) {
        if ((wordBoxBoundariesEdited || lyricsReplaced) && defaultLyricMetaType == MidiFixer.META_WORDBOX) {
            List<MidiFixer.SyllableSpec> lyricSpecs = new ArrayList<MidiFixer.SyllableSpec>(syllables.size());
            for (int i = 0; i < syllables.size(); i++) {
                SyllableRow r = syllables.get(i);
                try {
                    byte[] pay = MidiFixer.encodeEditedText(r.displayText);
                    lyricSpecs.add(new MidiFixer.SyllableSpec(r.trackIndex, r.tick, MidiFixer.META_LYRIC, pay));
                } catch (IllegalArgumentException ex) {
                    if (showEncodingError) {
                        JOptionPane.showMessageDialog(this,
                                "Carattere non supportato nella sillaba #" + (i + 1) + ": " + r.displayText,
                                "Errore codifica", JOptionPane.ERROR_MESSAGE);
                    }
                    return null;
                }
            }
            byte[] withLyrics = MidiFixer.replaceSyllables(baseMidiBytes, originalEventKeys, defaultLyricTrackIndex, lyricSpecs);
            MidiFixer.Options wbOpts = new MidiFixer.Options();
            wbOpts.inputSource = MidiFixer.InputLyricSource.LYRIC;
            wbOpts.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
            wbOpts.stripAllRightsReserved = false;
            wbOpts.stripLeadingNewlines = false;
            wbOpts.stripLeadingLineSpaces = false;
            wbOpts.ignoreSingleUnsyncedLine = false;
            MidiFixer.Result wbRes = MidiFixer.fixBytes(withLyrics, wbOpts);
            return (wbRes.validMidi && wbRes.outputBytes != null) ? wbRes.outputBytes : withLyrics;
        }
        if (lyricsReplaced) {
            List<MidiFixer.SyllableSpec> specs = new ArrayList<MidiFixer.SyllableSpec>(syllables.size());
            for (int i = 0; i < syllables.size(); i++) {
                SyllableRow r = syllables.get(i);
                try {
                    byte[] pay = (!r.textEdited && r.originalPayload != null)
                            ? r.originalPayload
                            : MidiFixer.encodeEditedText(r.displayText);
                    specs.add(new MidiFixer.SyllableSpec(r.trackIndex, r.tick, defaultLyricMetaType, pay));
                } catch (IllegalArgumentException ex) {
                    if (showEncodingError) {
                        JOptionPane.showMessageDialog(this,
                                "Carattere non supportato nella sillaba #" + (i + 1) + ": " + r.displayText,
                                "Errore codifica", JOptionPane.ERROR_MESSAGE);
                    }
                    return null;
                }
            }
            return MidiFixer.replaceSyllables(baseMidiBytes, originalEventKeys, defaultLyricTrackIndex, specs);
        }
        List<MidiFixer.SyllableMove> moves = new ArrayList<MidiFixer.SyllableMove>();
        List<MidiFixer.SyllableSpec> insertions = new ArrayList<MidiFixer.SyllableSpec>();
        Set<Long> effectiveDeletedKeys = new LinkedHashSet<Long>(deletedEventKeys);
        Map<Long, List<SyllableRow>> rowsByKey = new HashMap<Long, List<SyllableRow>>();
        for (int i = 0; i < syllables.size(); i++) {
            SyllableRow r = syllables.get(i);
            if (r.eventIndex >= 0) {
                long key = (((long) r.trackIndex) << 32) | (r.eventIndex & 0xFFFFFFFFL);
                List<SyllableRow> grp = rowsByKey.get(Long.valueOf(key));
                if (grp == null) {
                    grp = new ArrayList<SyllableRow>();
                    rowsByKey.put(Long.valueOf(key), grp);
                }
                grp.add(r);
            }
        }
        Set<Long> handledKeys = new LinkedHashSet<Long>();
        Set<Long> seenInsertedTrackTicks = new LinkedHashSet<Long>();
        for (int i = 0; i < syllables.size(); i++) {
            SyllableRow r = syllables.get(i);
            if (r.eventIndex < 0) {
                try {
                    byte[] pay = MidiFixer.encodeEditedText(r.displayText);
                    insertions.add(new MidiFixer.SyllableSpec(r.trackIndex, r.tick, defaultLyricMetaType, pay));
                    long ttKey = (((long) r.trackIndex) << 40) ^ r.tick;
                    seenInsertedTrackTicks.add(Long.valueOf(ttKey));
                } catch (IllegalArgumentException ex) {
                    if (showEncodingError) {
                        JOptionPane.showMessageDialog(this,
                                "Carattere non supportato nella sillaba #" + (i + 1) + ": " + r.displayText,
                                "Errore codifica", JOptionPane.ERROR_MESSAGE);
                    }
                    return null;
                }
            } else {
                long key = (((long) r.trackIndex) << 32) | (r.eventIndex & 0xFFFFFFFFL);
                if (!handledKeys.add(Long.valueOf(key))) {
                    continue;
                }
                List<SyllableRow> grp = rowsByKey.get(Long.valueOf(key));
                boolean partialDel = partiallyDeletedKeys.contains(Long.valueOf(key));
                if (grp != null && (grp.size() > 1 || partialDel)) {
                    boolean anyChanged = partialDel;
                    long firstTick = grp.get(0).tick;
                    for (int g = 0; g < grp.size(); g++) {
                        SyllableRow gr = grp.get(g);
                        if (gr.tick != gr.originalTick || gr.textEdited) {
                            anyChanged = true;
                        }
                    }
                    if (anyChanged) {
                        StringBuilder combined = new StringBuilder();
                        for (int g = 0; g < grp.size(); g++) {
                            combined.append(grp.get(g).displayText);
                        }
                        try {
                            byte[] newPay = MidiFixer.encodeEditedText(combined.toString());
                            moves.add(new MidiFixer.SyllableMove(r.trackIndex, r.eventIndex, firstTick, newPay));
                        } catch (IllegalArgumentException ex) {
                            if (showEncodingError) {
                                JOptionPane.showMessageDialog(this,
                                        "Carattere non supportato nella riga #" + (i + 1) + ": " + combined,
                                        "Errore codifica", JOptionPane.ERROR_MESSAGE);
                            }
                            return null;
                        }
                    }
                } else {
                    long ttKey = (((long) r.trackIndex) << 40) ^ r.tick;
                    if (seenInsertedTrackTicks.contains(Long.valueOf(ttKey))) {
                        // Preserve editor row order when a newly inserted free-text row precedes this row at the same tick
                        byte[] pay;
                        if (!r.textEdited && r.originalPayload != null) {
                            pay = r.originalPayload;
                        } else {
                            try {
                                pay = MidiFixer.encodeEditedText(r.displayText);
                            } catch (IllegalArgumentException ex) {
                                if (showEncodingError) {
                                    JOptionPane.showMessageDialog(this,
                                            "Carattere non supportato nella sillaba #" + (i + 1) + ": " + r.displayText,
                                            "Errore codifica", JOptionPane.ERROR_MESSAGE);
                                }
                                return null;
                            }
                        }
                        effectiveDeletedKeys.add(Long.valueOf(key));
                        insertions.add(new MidiFixer.SyllableSpec(r.trackIndex, r.tick, defaultLyricMetaType, pay));
                    } else if (r.tick != r.originalTick || r.textEdited) {
                        byte[] newPay = null;
                        if (r.textEdited) {
                            try {
                                newPay = MidiFixer.encodeEditedText(r.displayText);
                            } catch (IllegalArgumentException ex) {
                                if (showEncodingError) {
                                    JOptionPane.showMessageDialog(this,
                                            "Carattere non supportato nella sillaba #" + (i + 1) + ": " + r.displayText,
                                            "Errore codifica", JOptionPane.ERROR_MESSAGE);
                                }
                                return null;
                            }
                        }
                        moves.add(new MidiFixer.SyllableMove(r.trackIndex, r.eventIndex, r.tick, newPay));
                    }
                }
            }
        }
        if (moves.isEmpty() && effectiveDeletedKeys.isEmpty() && insertions.isEmpty()) {
            return baseMidiBytes;
        }
        return MidiFixer.applySyllableEdits(baseMidiBytes, moves, effectiveDeletedKeys, defaultLyricTrackIndex, insertions);
    }

    private void saveChanges() {
        if (!stopActiveCellEdit()) {
            return;
        }
        if (!lyricsReplaced && pendingImportedChords.isEmpty()
                && deletedEventKeys.isEmpty() && partiallyDeletedKeys.isEmpty()) {
            boolean anyChange = false;
            for (int i = 0; i < syllables.size(); i++) {
                SyllableRow r = syllables.get(i);
                if (r.eventIndex < 0 || r.tick != r.originalTick || r.textEdited) {
                    anyChange = true;
                    break;
                }
            }
            if (!anyChange) {
                JOptionPane.showMessageDialog(this, "Nessuna modifica da applicare.", "Info",
                        JOptionPane.INFORMATION_MESSAGE);
                return;
            }
        }
        byte[] updated = buildUpdatedMidiBytes(true);
        if (updated == null) {
            return;
        }
        if (saveCallback != null && saveCallback.onSave(updated)) {
            dirty = false;
            stopPlayback();
            dispose();
        }
    }

    private void attemptClose() {
        if (dirty) {
            int choice = JOptionPane.showConfirmDialog(this,
                    "Ci sono modifiche non applicate. Vuoi chiudere senza applicarle?",
                    "Modifiche non applicate",
                    JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (choice != JOptionPane.YES_OPTION) {
                return;
            }
        }
        stopPlayback();
        dispose();
    }

    private void startPlayback() {
        stopPlayback();
        try {
            byte[] playBytes = buildUpdatedMidiBytes(false);
            if (playBytes == null) {
                playBytes = baseMidiBytes;
            }

            Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(playBytes));
            sequencer = MidiSystem.getSequencer();
            sequencer.open();
            sequencer.setSequence(seq);
            if (selectedSyllableIdx >= 0 && selectedSyllableIdx < syllables.size()) {
                long start = Math.max(0L, syllables.get(selectedSyllableIdx).tick - timingInfo.ppqn);
                sequencer.setTickPosition(start);
            }
            sequencer.start();
            playButton.setEnabled(false);
            stopButton.setEnabled(true);

            playheadTimer = new Timer(40, e -> {
                if (sequencer == null || !sequencer.isRunning()) {
                    stopPlayback();
                    return;
                }
                playheadTick = sequencer.getTickPosition();
                pianoRoll.repaint();
            });
            playheadTimer.start();
        } catch (Exception ex) {
            stopPlayback();
            JOptionPane.showMessageDialog(this,
                    "Impossibile avviare la riproduzione MIDI: " + ex.getMessage(),
                    "Audio MIDI", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void stopPlayback() {
        if (playheadTimer != null) {
            playheadTimer.stop();
            playheadTimer = null;
        }
        if (sequencer != null) {
            try {
                if (sequencer.isRunning()) {
                    sequencer.stop();
                }
                sequencer.close();
            } catch (Exception ignored) {}
            sequencer = null;
        }
        playheadTick = -1;
        playButton.setEnabled(true);
        stopButton.setEnabled(false);
        pianoRoll.repaint();
    }

    private String findNoteLabelAtTick(long tick) {
        for (int i = 0; i < activeNotes.size(); i++) {
            MidiFixer.MidiNote n = activeNotes.get(i);
            if (n.startTick == tick) {
                return formatPitch(n.pitch);
            }
            if (n.startTick > tick) {
                break;
            }
        }
        return "\u2014";
    }

    private static String formatPitch(int pitch) {
        int octave = (pitch / 12) - 1;
        return NOTE_NAMES[pitch % 12] + octave;
    }

    private void updateStatus() {
        int moved = 0;
        for (int i = 0; i < syllables.size(); i++) {
            if (syllables.get(i).tick != syllables.get(i).originalTick || syllables.get(i).textEdited) {
                moved++;
            }
        }
        String selInfo = "";
        if (selectedSyllableIdx >= 0 && selectedSyllableIdx < syllables.size()) {
            SyllableRow r = syllables.get(selectedSyllableIdx);
            selInfo = (r.freeText ? "Testo libero #" : "Sillaba #") + (selectedSyllableIdx + 1)
                    + " \"" + cleanSingleLine(r.displayText)
                    + "\" @ tick " + r.tick + " (nota: " + (r.freeText ? "Libero" : findNoteLabelAtTick(r.tick)) + ")  |  ";
        }
        statusLabel.setText(selInfo + "Note nel canale: " + activeNotes.size()
                + "  |  Modifiche pendenti: " + moved);
    }

    private static String cleanSingleLine(String s) {
        return s.replace("\n", "\u21b5");
    }

    // --- Table model ---

    private final class SyllableTableModel extends AbstractTableModel {
        private final String[] cols = {"#", "Sillaba", "Tick", "Nota"};

        @Override
        public int getRowCount() {
            return syllables.size();
        }

        @Override
        public int getColumnCount() {
            return cols.length;
        }

        @Override
        public String getColumnName(int column) {
            return cols[column];
        }

        @Override
        public boolean isCellEditable(int rowIndex, int columnIndex) {
            return columnIndex == 1 || columnIndex == 2;
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            SyllableRow r = syllables.get(rowIndex);
            switch (columnIndex) {
                case 0: return Integer.valueOf(rowIndex + 1);
                case 1: return cleanSingleLine(r.displayText);
                case 2: return Long.valueOf(r.tick);
                case 3: return r.freeText ? "Libero" : findNoteLabelAtTick(r.tick);
                default: return "";
            }
        }

        @Override
        public void setValueAt(Object aValue, int rowIndex, int columnIndex) {
            if (aValue == null || rowIndex < 0 || rowIndex >= syllables.size()) {
                return;
            }
            if (columnIndex == 1) {
                SyllableRow r = syllables.get(rowIndex);
                String val = aValue.toString().replace("\u21b5", "\n");
                if (!val.equals(r.displayText)) {
                    r.displayText = val;
                    r.textEdited = true;
                    dirty = true;
                    fireTableRowsUpdated(rowIndex, rowIndex);
                    pianoRoll.repaint();
                    updateStatus();
                }
            } else if (columnIndex == 2) {
                SyllableRow r = syllables.get(rowIndex);
                try {
                    long parsed = Long.parseLong(aValue.toString().trim());
                    if (parsed < 0L) {
                        parsed = 0L;
                    } else if (parsed > MAX_MIDI_VLQ_TICK) {
                        parsed = MAX_MIDI_VLQ_TICK;
                    }
                    if (parsed != r.tick) {
                        r.tick = parsed;
                        dirty = true;
                        fireTableRowsUpdated(rowIndex, rowIndex);
                        updateRollSizes();
                        scrollToTick(r.tick);
                        updateStatus();
                    }
                } catch (NumberFormatException ignored) {
                    // keep previous tick
                }
            }
        }
    }

    // --- Piano Roll custom component ---

    private static final class SyllableHit {
        final int index;
        final int splitCharIndex;
        final int splitPixelX;
        final boolean mergeWithPrevious;
        final boolean exactHit;

        SyllableHit(int index, int splitCharIndex, int splitPixelX, boolean mergeWithPrevious, boolean exactHit) {
            this.index = index;
            this.splitCharIndex = splitCharIndex;
            this.splitPixelX = splitPixelX;
            this.mergeWithPrevious = mergeWithPrevious;
            this.exactHit = exactHit;
        }
    }

    private final class PianoRollPanel extends JPanel {
        private MidiFixer.MidiNote hoveredNote = null;
        private int draggingSyllableIdx = -1;
        private long[] dragStartTicks = null;
        private boolean dirtyBeforeDrag = false;
        private int pressX = 0;
        private int pressY = 0;
        private boolean didDragSyllable = false;
        private SyllableHit pendingPillHit = null;
        private SyllableHit hoveredPillHit = null;

        PianoRollPanel() {
            setBackground(Color.WHITE);
            MouseAdapter mouse = new MouseAdapter() {
                @Override
                public void mouseMoved(MouseEvent e) {
                    if (e.getY() < LYRIC_LANE_HEIGHT) {
                        SyllableHit sh = hitTestSyllableDetail(e.getPoint());
                        boolean changed = (hoveredNote != null) || !samePillHit(hoveredPillHit, sh);
                        hoveredNote = null;
                        hoveredPillHit = sh;
                        if (changed) {
                            if (sh != null && sh.exactHit && splitMergeClickCheck.isSelected()) {
                                SyllableRow r = syllables.get(sh.index);
                                if (sh.mergeWithPrevious && sh.index > 0) {
                                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                                    String prevTxt = cleanSingleLine(syllables.get(sh.index - 1).displayText);
                                    String curTxt = cleanSingleLine(r.displayText);
                                    setToolTipText("Clicca qui per unire \"" + curTxt + "\" con \"" + prevTxt + "\"");
                                } else if (sh.splitCharIndex > 0) {
                                    setCursor(Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR));
                                    String l = cleanSingleLine(r.displayText.substring(0, sh.splitCharIndex));
                                    String rt = cleanSingleLine(r.displayText.substring(sh.splitCharIndex));
                                    setToolTipText("Clicca qui per dividere: \"" + l + " | " + rt + "\" (trascina per spostare)");
                                } else {
                                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                                    setToolTipText("Trascina per spostare la sillaba");
                                }
                            } else if (sh != null) {
                                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                                setToolTipText("Trascina per spostare la sillaba");
                            } else {
                                setCursor(Cursor.getDefaultCursor());
                                setToolTipText("Doppio clic per inserire testo libero");
                            }
                            repaint();
                        }
                        return;
                    }
                    MidiFixer.MidiNote hit = hitTestNote(e.getPoint());
                    if (hit != hoveredNote || hoveredPillHit != null) {
                        hoveredNote = hit;
                        hoveredPillHit = null;
                        setCursor(hit != null
                                ? Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                                : Cursor.getDefaultCursor());
                        setToolTipText(hit != null
                                ? formatPitch(hit.pitch) + " (Ch " + (hit.channel + 1) + ") — tick " + hit.startTick
                                : null);
                        repaint();
                    }
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    if (hoveredNote != null || hoveredPillHit != null) {
                        hoveredNote = null;
                        hoveredPillHit = null;
                        repaint();
                    }
                }

                @Override
                public void mousePressed(MouseEvent e) {
                    if (!javax.swing.SwingUtilities.isLeftMouseButton(e)) {
                        return;
                    }
                    if (e.getY() < LYRIC_LANE_HEIGHT) {
                        pressX = e.getX();
                        pressY = e.getY();
                        didDragSyllable = false;
                        pendingPillHit = null;
                        SyllableHit sh = hitTestSyllableDetail(e.getPoint());
                        if (sh != null) {
                            selectSyllable(sh.index, false);
                            draggingSyllableIdx = sh.index;
                            dirtyBeforeDrag = dirty;
                            dragStartTicks = new long[syllables.size()];
                            for (int i = 0; i < syllables.size(); i++) {
                                dragStartTicks[i] = syllables.get(i).tick;
                            }
                            if (sh.exactHit) {
                                pendingPillHit = sh;
                            }
                        } else if (e.getClickCount() >= 2) {
                            promptAddFreeText(xToTick(e.getX()));
                        }
                        return;
                    }
                    MidiFixer.MidiNote hit = hitTestNote(e.getPoint());
                    if (hit != null && selectedSyllableIdx >= 0 && selectedSyllableIdx < syllables.size()) {
                        if (syllables.get(selectedSyllableIdx).freeText) {
                            statusLabel.setText("Testo libero: non agganciato alle note (trascina nella fascia Sillabe, modifica il Tick, o premi Ctrl+L).");
                            return;
                        }
                        snapSyllableToTick(selectedSyllableIdx, hit.startTick, true);
                    }
                }

                @Override
                public void mouseDragged(MouseEvent e) {
                    if (draggingSyllableIdx >= 0 && draggingSyllableIdx < syllables.size()) {
                        if (!didDragSyllable) {
                            if (Math.abs(e.getX() - pressX) <= 3 && Math.abs(e.getY() - pressY) <= 3) {
                                return;
                            }
                            didDragSyllable = true;
                            pendingPillHit = null;
                        }
                        long tick = xToTick(e.getX());
                        boolean isFree = syllables.get(draggingSyllableIdx).freeText;
                        int dragMode = e.isControlDown()
                                ? (e.isShiftDown() ? DRAG_MODE_ALL : DRAG_MODE_FOLLOWING)
                                : DRAG_MODE_SINGLE;
                        if (!isFree && !(e.isShiftDown() && !e.isControlDown())) {
                            // Magnetic snap to nearest note onset within 16 pixels
                            long bestTick = tick;
                            int bestPx = 16;
                            for (int i = 0; i < activeNotes.size(); i++) {
                                long nt = activeNotes.get(i).startTick;
                                int dx = Math.abs(tickToX(nt) - e.getX());
                                if (dx < bestPx) {
                                    bestPx = dx;
                                    bestTick = nt;
                                }
                            }
                            tick = bestTick;
                        }
                        if (dragStartTicks != null && dragStartTicks.length == syllables.size()) {
                            long delta = shiftSyllableTicksFromSnapshot(
                                    syllables, dragStartTicks, draggingSyllableIdx, tick, dragMode);
                            dirty = dirtyBeforeDrag || (delta != 0L);
                            if (!syllables.isEmpty()) {
                                tableModel.fireTableRowsUpdated(0, syllables.size() - 1);
                            }
                            pianoRoll.repaint();
                            rulerHeader.repaint();
                            if (dragMode == DRAG_MODE_ALL) {
                                statusLabel.setText("Ctrl+Shift: spostate tutte le " + syllables.size()
                                        + " sillabe di " + (delta >= 0 ? "+" : "") + delta + " tick.");
                            } else if (dragMode == DRAG_MODE_FOLLOWING) {
                                int movedCount = syllables.size() - draggingSyllableIdx;
                                statusLabel.setText("Ctrl: spostate " + movedCount
                                        + " sillabe (da questa in poi) di " + (delta >= 0 ? "+" : "") + delta + " tick.");
                            } else {
                                updateStatus();
                            }
                        } else {
                            snapSyllableToTick(draggingSyllableIdx, tick, false);
                        }
                    }
                }

                @Override
                public void mouseReleased(MouseEvent e) {
                    if (!javax.swing.SwingUtilities.isLeftMouseButton(e)) {
                        return;
                    }
                    if (!didDragSyllable && splitMergeClickCheck.isSelected() && pendingPillHit != null) {
                        SyllableHit sh = pendingPillHit;
                        if (sh.mergeWithPrevious && sh.index > 0) {
                            mergeSyllableWithPrevious(sh.index);
                        } else if (sh.splitCharIndex > 0) {
                            splitSyllableAt(sh.index, sh.splitCharIndex);
                        }
                        hoveredPillHit = hitTestSyllableDetail(e.getPoint());
                        repaint();
                    }
                    draggingSyllableIdx = -1;
                    dragStartTicks = null;
                    pendingPillHit = null;
                    didDragSyllable = false;
                }
            };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
        }

        private boolean samePillHit(SyllableHit a, SyllableHit b) {
            if (a == b) {
                return true;
            }
            if (a == null || b == null) {
                return false;
            }
            return a.index == b.index && a.splitCharIndex == b.splitCharIndex
                    && a.splitPixelX == b.splitPixelX
                    && a.mergeWithPrevious == b.mergeWithPrevious
                    && a.exactHit == b.exactHit;
        }

        private MidiFixer.MidiNote hitTestNote(Point p) {
            if (p.y < LYRIC_LANE_HEIGHT) {
                return null;
            }
            for (int i = activeNotes.size() - 1; i >= 0; i--) {
                MidiFixer.MidiNote n = activeNotes.get(i);
                int x1 = tickToX(n.startTick);
                int x2 = Math.max(x1 + 8, tickToX(n.endTick));
                int y = pitchToY(n.pitch);
                if (p.x >= x1 - 2 && p.x <= x2 + 2 && p.y >= y && p.y <= y + ROW_HEIGHT) {
                    return n;
                }
            }
            return null;
        }

        private int firstVisibleCharIndex(String label) {
            for (int k = 0; k < label.length(); k++) {
                if (!Character.isWhitespace(label.charAt(k))) {
                    return k;
                }
            }
            return -1;
        }

        private int measureLabelWidth(String label, FontMetrics fmBase, FontMetrics fmBold) {
            int firstVis = firstVisibleCharIndex(label);
            if (firstVis < 0) {
                return fmBase.stringWidth(label);
            }
            int w = 0;
            if (firstVis > 0) {
                w += fmBase.stringWidth(label.substring(0, firstVis));
            }
            w += fmBold.stringWidth(label.substring(firstVis, firstVis + 1));
            if (firstVis + 1 < label.length()) {
                w += fmBase.stringWidth(label.substring(firstVis + 1));
            }
            return w;
        }

        private int[] computeCharBoundaries(String label, FontMetrics fmBase, FontMetrics fmBold) {
            int n = label.length();
            int[] bx = new int[n + 1];
            int firstVis = firstVisibleCharIndex(label);
            int cur = 0;
            bx[0] = 0;
            for (int k = 0; k < n; k++) {
                String ch = label.substring(k, k + 1);
                cur += (k == firstVis) ? fmBold.stringWidth(ch) : fmBase.stringWidth(ch);
                bx[k + 1] = cur;
            }
            return bx;
        }

        private SyllableHit hitTestSyllableDetail(Point p) {
            if (p.y < 0 || p.y >= LYRIC_LANE_HEIGHT) {
                return null;
            }
            Font baseFont = getFont().deriveFont(Font.PLAIN, 11.5f);
            Font boldFont = baseFont.deriveFont(Font.BOLD);
            FontMetrics fmBase = getFontMetrics(baseFont);
            FontMetrics fmBold = getFontMetrics(boldFont);

            // 1. Exact pill interior hit in reverse paint order (topmost pill wins)
            for (int i = syllables.size() - 1; i >= 0; i--) {
                SyllableRow r = syllables.get(i);
                int x = tickToX(r.tick);
                int py = (i % 2 == 0) ? 5 : 24;
                String label = cleanSingleLine(r.displayText);
                if (label.isEmpty()) {
                    label = "\u00b7";
                }
                int tw = measureLabelWidth(label, fmBase, fmBold);
                int pw = Math.max(20, tw + 10);
                if (p.x >= x && p.x <= x + pw && p.y >= py && p.y <= py + 17) {
                    if (i > 0 && p.x <= x + 6) {
                        return new SyllableHit(i, -1, -1, true, true);
                    }
                    if (r.displayText.length() >= 2) {
                        int relX = p.x - (x + 5);
                        if (relX >= 2 && relX <= tw - 2) {
                            int[] bx = computeCharBoundaries(label, fmBase, fmBold);
                            int bestK = -1;
                            int bestDist = Integer.MAX_VALUE;
                            for (int k = 1; k < r.displayText.length(); k++) {
                                int d = Math.abs(relX - bx[k]);
                                if (d < bestDist) {
                                    bestDist = d;
                                    bestK = k;
                                }
                            }
                            if (bestK > 0) {
                                return new SyllableHit(i, bestK, x + 5 + bx[bestK], false, true);
                            }
                        }
                    }
                    return new SyllableHit(i, -1, -1, false, true);
                }
            }

            // 2. Just to the left of a pill (merge with previous if i > 0)
            for (int i = syllables.size() - 1; i >= 1; i--) {
                SyllableRow r = syllables.get(i);
                int x = tickToX(r.tick);
                int py = (i % 2 == 0) ? 5 : 24;
                if (p.x >= x - 10 && p.x < x && p.y >= py && p.y <= py + 17) {
                    return new SyllableHit(i, -1, -1, true, true);
                }
            }

            // 3. Fallback: nearest syllable on the clicked row within 28px (select/drag only)
            int clickedRow = (p.y < 23) ? 0 : 1;
            int bestIdx = -1;
            int bestDist = 28;
            for (int i = 0; i < syllables.size(); i++) {
                if ((i % 2) != clickedRow) {
                    continue;
                }
                int sx = tickToX(syllables.get(i).tick);
                int d = Math.abs(p.x - sx);
                if (d < bestDist) {
                    bestDist = d;
                    bestIdx = i;
                }
            }
            return (bestIdx >= 0) ? new SyllableHit(bestIdx, -1, -1, false, false) : null;
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g;
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            Rectangle clip = g2.getClipBounds();
            int clipL = (clip != null) ? clip.x : 0;
            int clipR = (clip != null) ? clip.x + clip.width : getWidth();

            // 1. Lyric lane background
            g2.setColor(new Color(248, 249, 252));
            g2.fillRect(clipL, 0, clipR - clipL, LYRIC_LANE_HEIGHT);
            g2.setColor(new Color(200, 208, 220));
            g2.drawLine(clipL, LYRIC_LANE_HEIGHT - 1, clipR, LYRIC_LANE_HEIGHT - 1);

            // 2. Pitch rows shading
            for (int p = minPitch; p <= maxPitch; p++) {
                int y = pitchToY(p);
                int pc = p % 12;
                boolean black = (pc == 1 || pc == 3 || pc == 6 || pc == 8 || pc == 10);
                g2.setColor(black ? new Color(242, 244, 248) : Color.WHITE);
                g2.fillRect(clipL, y, clipR - clipL, ROW_HEIGHT);
                g2.setColor(pc == 0 ? new Color(208, 214, 224) : new Color(235, 237, 242));
                g2.drawLine(clipL, y + ROW_HEIGHT, clipR, y + ROW_HEIGHT);
            }

            // 3. Beat / Bar grid lines
            long startBeat = Math.max(0L, (long) Math.floor((clipL - 12) / pixelsPerBeat));
            long endBeat = (long) Math.ceil((clipR - 12) / pixelsPerBeat) + 1;
            for (long beat = startBeat; beat <= endBeat; beat++) {
                int x = tickToX(beat * timingInfo.ppqn);
                boolean isBar = (beat % 4 == 0);
                g2.setColor(isBar ? new Color(195, 203, 215) : new Color(232, 236, 242));
                g2.drawLine(x, LYRIC_LANE_HEIGHT, x, getHeight());
            }

            // Build set of snapped ticks for green note highlighting
            Map<Long, Boolean> snappedTicks = new HashMap<Long, Boolean>();
            for (int i = 0; i < syllables.size(); i++) {
                snappedTicks.put(Long.valueOf(syllables.get(i).tick), Boolean.TRUE);
            }

            // 4. MIDI Notes
            for (int i = 0; i < activeNotes.size(); i++) {
                MidiFixer.MidiNote n = activeNotes.get(i);
                int x1 = tickToX(n.startTick);
                int x2 = Math.max(x1 + 8, tickToX(n.endTick));
                if (x2 < clipL || x1 > clipR) {
                    continue;
                }
                int y = pitchToY(n.pitch) + 1;
                int h = ROW_HEIGHT - 2;
                boolean isSnapped = snappedTicks.containsKey(Long.valueOf(n.startTick));
                boolean isHover = (n == hoveredNote);
                if (isHover) {
                    g2.setColor(new Color(255, 165, 0));
                } else if (isSnapped) {
                    g2.setColor(new Color(46, 160, 88));
                } else {
                    g2.setColor(new Color(78, 134, 214));
                }
                g2.fillRoundRect(x1, y, x2 - x1, h, 4, 4);
                g2.setColor(isHover ? new Color(160, 80, 0) : new Color(35, 65, 110));
                g2.drawRoundRect(x1, y, x2 - x1, h, 4, 4);
            }

            // 5. Syllables in top lane + drop line for selected syllable
            Font baseFont = getFont().deriveFont(Font.PLAIN, 11.5f);
            Font boldFont = baseFont.deriveFont(Font.BOLD);
            g2.setFont(baseFont);
            FontMetrics fm = g2.getFontMetrics();
            FontMetrics fmBold = g2.getFontMetrics(boldFont);

            for (int i = 0; i < syllables.size(); i++) {
                SyllableRow r = syllables.get(i);
                int x = tickToX(r.tick);
                if (x + 120 < clipL || x - 40 > clipR) {
                    continue;
                }
                String label = cleanSingleLine(r.displayText);
                if (label.isEmpty()) {
                    label = "\u00b7";
                }
                int tw = measureLabelWidth(label, fm, fmBold);
                int pw = Math.max(20, tw + 10);
                int py = (i % 2 == 0) ? 5 : 24;
                boolean sel = (i == selectedSyllableIdx);
                boolean isFree = r.freeText;

                if (sel) {
                    g2.setColor(isFree ? new Color(25, 145, 85, 160) : new Color(210, 45, 45, 140));
                    g2.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL,
                            0, new float[]{4, 4}, 0));
                    g2.drawLine(x, py + 17, x, getHeight());
                    g2.setStroke(new BasicStroke(1f));
                }

                if (isFree) {
                    g2.setColor(sel ? new Color(175, 238, 200) : new Color(212, 245, 226));
                } else {
                    g2.setColor(sel ? new Color(255, 232, 165) : new Color(235, 240, 250));
                }
                g2.fillRoundRect(x, py, pw, 17, 6, 6);
                if (isFree) {
                    g2.setColor(sel ? new Color(15, 120, 65) : new Color(55, 155, 100));
                } else {
                    g2.setColor(sel ? new Color(190, 90, 0) : new Color(145, 160, 185));
                }
                g2.drawRoundRect(x, py, pw, 17, 6, 6);

                // First visible char in red, matching main preview convention
                int firstVis = -1;
                for (int k = 0; k < label.length(); k++) {
                    if (!Character.isWhitespace(label.charAt(k))) {
                        firstVis = k;
                        break;
                    }
                }
                int tx = x + 5;
                int ty = py + 12;
                if (firstVis >= 0) {
                    if (firstVis > 0) {
                        String pre = label.substring(0, firstVis);
                        g2.setFont(baseFont);
                        g2.setColor(Color.DARK_GRAY);
                        g2.drawString(pre, tx, ty);
                        tx += fm.stringWidth(pre);
                    }
                    String chStr = label.substring(firstVis, firstVis + 1);
                    g2.setFont(boldFont);
                    g2.setColor(new Color(200, 0, 0));
                    g2.drawString(chStr, tx, ty);
                    tx += g2.getFontMetrics(boldFont).stringWidth(chStr);
                    if (firstVis + 1 < label.length()) {
                        g2.setFont(baseFont);
                        g2.setColor(Color.BLACK);
                        g2.drawString(label.substring(firstVis + 1), tx, ty);
                    }
                } else {
                    g2.setFont(baseFont);
                    g2.setColor(Color.GRAY);
                    g2.drawString(label, tx, ty);
                }

                if (splitMergeClickCheck.isSelected() && hoveredPillHit != null
                        && hoveredPillHit.exactHit && hoveredPillHit.index == i) {
                    if (hoveredPillHit.mergeWithPrevious && i > 0) {
                        g2.setColor(new Color(220, 75, 20));
                        g2.fillRoundRect(x - 9, py, 14, 17, 5, 5);
                        g2.setColor(Color.WHITE);
                        g2.setFont(boldFont);
                        g2.drawString("\u00ab", x - 6, py + 12);
                    } else if (hoveredPillHit.splitCharIndex > 0 && hoveredPillHit.splitPixelX >= 0) {
                        g2.setColor(new Color(220, 30, 30));
                        g2.setStroke(new BasicStroke(1.8f));
                        g2.drawLine(hoveredPillHit.splitPixelX, py + 1, hoveredPillHit.splitPixelX, py + 16);
                        g2.setStroke(new BasicStroke(1f));
                    }
                }
            }

            // 6. Playhead
            if (playheadTick >= 0) {
                int px = tickToX(playheadTick);
                g2.setColor(new Color(220, 20, 20));
                g2.setStroke(new BasicStroke(2f));
                g2.drawLine(px, 0, px, getHeight());
                g2.setStroke(new BasicStroke(1f));
            }
        }
    }

    private final class PianoKeysHeader extends JPanel {
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            g.setColor(new Color(235, 238, 244));
            g.fillRect(0, 0, getWidth(), LYRIC_LANE_HEIGHT);
            g.setColor(Color.DARK_GRAY);
            g.setFont(getFont().deriveFont(Font.BOLD, 10f));
            g.drawString("Sillabe", 4, 28);
            g.setColor(new Color(190, 198, 210));
            g.drawLine(0, LYRIC_LANE_HEIGHT - 1, getWidth(), LYRIC_LANE_HEIGHT - 1);

            g.setFont(getFont().deriveFont(Font.PLAIN, 10f));
            for (int p = minPitch; p <= maxPitch; p++) {
                int y = pitchToY(p);
                int pc = p % 12;
                boolean black = (pc == 1 || pc == 3 || pc == 6 || pc == 8 || pc == 10);
                g.setColor(black ? new Color(65, 70, 82) : Color.WHITE);
                g.fillRect(0, y, getWidth() - 1, ROW_HEIGHT);
                g.setColor(new Color(195, 200, 210));
                g.drawLine(0, y + ROW_HEIGHT, getWidth(), y + ROW_HEIGHT);
                if (pc == 0 || !black) {
                    g.setColor(pc == 0 ? new Color(20, 50, 120) : Color.DARK_GRAY);
                    g.drawString(formatPitch(p), 5, y + ROW_HEIGHT - 3);
                }
            }
        }
    }

    private final class BarRulerHeader extends JPanel {
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Rectangle clip = g.getClipBounds();
            int clipL = (clip != null) ? clip.x : 0;
            int clipR = (clip != null) ? clip.x + clip.width : getWidth();
            g.setColor(new Color(235, 238, 244));
            g.fillRect(clipL, 0, clipR - clipL, getHeight());
            g.setColor(new Color(185, 192, 204));
            g.drawLine(clipL, getHeight() - 1, clipR, getHeight() - 1);

            g.setFont(getFont().deriveFont(Font.PLAIN, 10f));
            long startBeat = Math.max(0L, (long) Math.floor((clipL - 12) / pixelsPerBeat));
            long endBeat = (long) Math.ceil((clipR - 12) / pixelsPerBeat) + 1;
            for (long beat = startBeat; beat <= endBeat; beat++) {
                int x = tickToX(beat * timingInfo.ppqn);
                if (beat % 4 == 0) {
                    g.setColor(Color.DARK_GRAY);
                    g.drawLine(x, 4, x, getHeight() - 1);
                    g.drawString("Mis. " + (beat / 4 + 1), x + 3, 16);
                } else {
                    g.setColor(new Color(165, 172, 184));
                    g.drawLine(x, getHeight() - 7, x, getHeight() - 1);
                }
            }
            if (!pendingImportedChords.isEmpty()) {
                Font chordFont = getFont().deriveFont(Font.BOLD, 10f);
                g.setFont(chordFont);
                FontMetrics cfm = g.getFontMetrics(chordFont);
                for (int i = 0; i < pendingImportedChords.size(); i++) {
                    ImportedChordAnchor a = pendingImportedChords.get(i);
                    int cx = tickToX(resolveAnchorTick(a));
                    if (cx + 80 < clipL || cx - 20 > clipR) {
                        continue;
                    }
                    int cw = Math.max(18, cfm.stringWidth(a.chord) + 8);
                    g.setColor(new Color(108, 60, 175));
                    g.fillRoundRect(cx, 3, cw, 17, 5, 5);
                    g.setColor(Color.WHITE);
                    g.drawString(a.chord, cx + 4, 15);
                }
            }
        }
    }
}
