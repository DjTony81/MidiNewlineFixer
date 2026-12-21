import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequence;
import javax.sound.midi.Sequencer;
import javax.swing.BorderFactory;
import javax.swing.DefaultCellEditor;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.TableColumn;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Finestra di Editor MIDI generico completo:
 * - Mixer Canali (1-16): strumento GM, volume CC 7, pan CC 10, reverb CC 91, chorus CC 93, trasposizione, mute/solo
 * - Tempo (BPM) e Metadati (FF 51, FF 58, FF 59, FF 03, FF 02, FF 06)
 * - Editor Accordi (Text, Lyric, %, WORDBOX: aggiunta, modifica, eliminazione, trasposizione, conversione formato)
 * - Lista Eventi MIDI completa con filtri, ricerca, aggiunta, modifica, duplicazione ed eliminazione
 * - Ascolto live con Mute/Solo e salvataggio in memoria tramite "Applica"
 */
public final class GenericMidiEditorDialog extends JDialog {

    public interface SaveCallback {
        boolean onSave(byte[] updatedMidiBytes);
    }

    private final SaveCallback saveCallback;
    private final MidiEditorModel model;
    private boolean dirty = false;

    // Transport / playback
    private Sequencer sequencer;
    private Timer playTimer;
    private final JLabel infoLabel = new JLabel();
    private final JButton btnPlayStop = new JButton("Play");
    private final JSlider posSlider = new JSlider(0, 1000, 0);
    private final JLabel posLabel = new JLabel("1:1:000 (tick 0)");
    private boolean updatingSlider = false;

    // Channel mute/solo state (shared between Mixer and live playback)
    private final boolean[] channelMuted = new boolean[16];
    private final boolean[] channelSolo = new boolean[16];

    // Tab 1: Mixer
    private final JCheckBox chkOnlyActiveChannels = new JCheckBox("Mostra solo canali attivi", true);
    private final MixerTableModel mixerTableModel = new MixerTableModel();
    private final JTable mixerTable = new JTable(mixerTableModel);
    private final JSpinner spGlobalTranspose = new JSpinner(new SpinnerNumberModel(0, -24, 24, 1));
    private final JCheckBox chkTransposeChordsToo = new JCheckBox("Includi accordi", true);

    // Tab 2: Tempo & Metadata
    private final TempoTableModel tempoTableModel = new TempoTableModel();
    private final JTable tempoTable = new JTable(tempoTableModel);
    private final JSpinner spTargetBpm = new JSpinner(new SpinnerNumberModel(120.0, 20.0, 300.0, 1.0));
    private final MetaTableModel metaTableModel = new MetaTableModel();
    private final JTable metaTable = new JTable(metaTableModel);

    // Tab 3: Chords
    private final ChordTableModel chordTableModel = new ChordTableModel();
    private final JTable chordTable = new JTable(chordTableModel);
    private final JSpinner spChordTranspose = new JSpinner(new SpinnerNumberModel(0, -12, 12, 1));
    private final JCheckBox chkPreferFlats = new JCheckBox("Bemolli (b)", false);
    private final JComboBox<MidiEditorModel.ChordFormat> cmbChordTargetFmt =
            new JComboBox<MidiEditorModel.ChordFormat>(MidiEditorModel.ChordFormat.values());

    // Tab 4: Event List
    private final JComboBox<String> cmbFilterTrack = new JComboBox<String>();
    private final JComboBox<String> cmbFilterChannel = new JComboBox<String>();
    private final JComboBox<String> cmbFilterKind = new JComboBox<String>(new String[]{
            "Tutti i tipi", "Note (On/Off)", "Control Change (CC)", "Program Change",
            "Tempo & Metadati", "Lyric & Text", "SysEx", "Pitch Bend / Aftertouch"
    });
    private final JTextField txtEventSearch = new JTextField(16);
    private final EventListTableModel eventTableModel = new EventListTableModel();
    private final JTable eventTable = new JTable(eventTableModel);
    private final JLabel eventCountLabel = new JLabel();

    // Bottom bar
    private final JLabel statusLabel = new JLabel("Pronto.");
    private final JButton btnApply = new JButton("Applica");

    public GenericMidiEditorDialog(Window owner, String fileName, byte[] midiBytes, SaveCallback saveCallback) {
        super(owner, "Editor MIDI — " + fileName, ModalityType.APPLICATION_MODAL);
        this.saveCallback = saveCallback;
        this.model = MidiEditorModel.parse(midiBytes);

        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                attemptClose();
            }
        });

        initLayout();
        refreshAllViews();

        setPreferredSize(new Dimension(1120, 720));
        setMinimumSize(new Dimension(880, 560));
        pack();
        setLocationRelativeTo(owner);
    }

    private void initLayout() {
        JPanel root = new JPanel(new BorderLayout(6, 6));
        root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        // Top: file info + playback transport
        JPanel topPanel = new JPanel(new BorderLayout(6, 4));
        infoLabel.setFont(infoLabel.getFont().deriveFont(Font.BOLD));
        topPanel.add(infoLabel, BorderLayout.NORTH);

        JPanel transport = new JPanel(new BorderLayout(8, 0));
        transport.setBorder(BorderFactory.createTitledBorder("Ascolto live (applica Mixer, Tempo e Mute/Solo)"));
        JPanel playBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        btnPlayStop.addActionListener(e -> togglePlayStop());
        JButton btnRewind = new JButton("|< Inizio");
        btnRewind.addActionListener(e -> seekToTick(0L));
        playBtns.add(btnPlayStop);
        playBtns.add(btnRewind);
        transport.add(playBtns, BorderLayout.WEST);

        posSlider.addChangeListener(e -> {
            if (!updatingSlider && !posSlider.getValueIsAdjusting()) {
                long maxT = Math.max(1L, model.getMaxTick());
                long target = (long) ((posSlider.getValue() / 1000.0) * maxT);
                seekToTick(target);
            }
        });
        transport.add(posSlider, BorderLayout.CENTER);
        posLabel.setPreferredSize(new Dimension(170, 22));
        transport.add(posLabel, BorderLayout.EAST);
        topPanel.add(transport, BorderLayout.SOUTH);
        root.add(topPanel, BorderLayout.NORTH);

        // Center: 4 tabs
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Mixer Canali (1-16)", buildMixerTab());
        tabs.addTab("Tempo (BPM) & Metadati", buildTempoMetaTab());
        tabs.addTab("Editor Accordi", buildChordsTab());
        tabs.addTab("Lista Eventi MIDI", buildEventListTab());
        root.add(tabs, BorderLayout.CENTER);

        // Bottom: status + Applica / Chiudi
        JPanel bottom = new JPanel(new BorderLayout(8, 0));
        bottom.add(statusLabel, BorderLayout.CENTER);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        btnApply.setFont(btnApply.getFont().deriveFont(Font.BOLD));
        btnApply.setToolTipText("Applica tutte le modifiche MIDI in memoria (usa Elabora/Salva per scrivere su disco)");
        btnApply.addActionListener(e -> applyChanges());
        JButton btnClose = new JButton("Chiudi");
        btnClose.addActionListener(e -> attemptClose());
        actions.add(btnApply);
        actions.add(btnClose);
        bottom.add(actions, BorderLayout.EAST);
        root.add(bottom, BorderLayout.SOUTH);

        setContentPane(root);
    }

    // ==================== Tab 1: Mixer ====================

    private JPanel buildMixerTab() {
        JPanel p = new JPanel(new BorderLayout(6, 6));
        p.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));

        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        chkOnlyActiveChannels.addActionListener(e -> mixerTableModel.reload());
        bar.add(chkOnlyActiveChannels);

        bar.add(new JLabel(" | Trasponi brano (±):"));
        spGlobalTranspose.setPreferredSize(new Dimension(58, 24));
        bar.add(spGlobalTranspose);
        bar.add(chkTransposeChordsToo);
        JButton btnDoTranspose = new JButton("Trasponi");
        btnDoTranspose.addActionListener(e -> transposeWholeSong());
        bar.add(btnDoTranspose);

        JButton btnResetMute = new JButton("Reset Mute/Solo");
        btnResetMute.addActionListener(e -> {
            for (int i = 0; i < 16; i++) {
                channelMuted[i] = false;
                channelSolo[i] = false;
            }
            mixerTableModel.fireTableDataChanged();
            restartPlaybackIfPlaying();
        });
        bar.add(btnResetMute);

        JButton btnRemoveMuted = new JButton("Elimina canali mutati dal MIDI");
        btnRemoveMuted.setToolTipText("Rimuove permanentemente gli eventi dei canali in Mute (o non in Solo) dal MIDI");
        btnRemoveMuted.addActionListener(e -> removeMutedChannelsAction());
        bar.add(btnRemoveMuted);
        p.add(bar, BorderLayout.NORTH);

        mixerTable.setRowHeight(24);
        mixerTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        // Combo editor for GM instruments
        String[] gmChoices = new String[128];
        for (int i = 0; i < 128; i++) {
            gmChoices[i] = String.format("%03d - %s", i, MidiEditorModel.GM_INSTRUMENTS[i]);
        }
        JComboBox<String> gmCombo = new JComboBox<String>(gmChoices);
        TableColumn progCol = mixerTable.getColumnModel().getColumn(3);
        progCol.setCellEditor(new DefaultCellEditor(gmCombo));
        progCol.setPreferredWidth(230);
        mixerTable.getColumnModel().getColumn(0).setPreferredWidth(55);
        mixerTable.getColumnModel().getColumn(1).setPreferredWidth(145);
        mixerTable.getColumnModel().getColumn(2).setPreferredWidth(55);
        mixerTable.getColumnModel().getColumn(4).setPreferredWidth(70);
        mixerTable.getColumnModel().getColumn(5).setPreferredWidth(65);
        mixerTable.getColumnModel().getColumn(6).setPreferredWidth(65);
        mixerTable.getColumnModel().getColumn(7).setPreferredWidth(65);
        mixerTable.getColumnModel().getColumn(8).setPreferredWidth(70);
        mixerTable.getColumnModel().getColumn(9).setPreferredWidth(50);
        mixerTable.getColumnModel().getColumn(10).setPreferredWidth(50);

        p.add(new JScrollPane(mixerTable), BorderLayout.CENTER);
        JLabel hint = new JLabel("Modifica Strumento GM, Volume (0-127), Pan (0=L, 64=C, 127=R), Reverb, Chorus o Trasponi (± semitoni) direttamente in tabella.");
        hint.setForeground(new Color(90, 90, 90));
        p.add(hint, BorderLayout.SOUTH);
        return p;
    }

    private void transposeWholeSong() {
        int semi = ((Number) spGlobalTranspose.getValue()).intValue();
        if (semi == 0) {
            return;
        }
        List<MidiEditorModel.ChannelSummary> channels = model.analyzeChannels();
        for (int i = 0; i < channels.size(); i++) {
            MidiEditorModel.ChannelSummary cs = channels.get(i);
            if (cs.active && cs.channel != 9 && cs.noteCount > 0) {
                model.applyChannelSettings(cs.channel, cs.program, cs.volume, cs.pan, cs.reverb, cs.chorus, semi);
            }
        }
        int chordsChanged = 0;
        if (chkTransposeChordsToo.isSelected()) {
            chordsChanged = model.transposeAllChords(semi, chkPreferFlats.isSelected());
        }
        spGlobalTranspose.setValue(0);
        markDirty("Brano trasposto di " + (semi > 0 ? "+" : "") + semi + " semitoni"
                + (chordsChanged > 0 ? " (" + chordsChanged + " accordi aggiornati)" : "") + ".");
        refreshAllViews();
        restartPlaybackIfPlaying();
    }

    private void removeMutedChannelsAction() {
        boolean anyMuted = false;
        boolean anySolo = false;
        for (int i = 0; i < 16; i++) {
            anyMuted |= channelMuted[i];
            anySolo |= channelSolo[i];
        }
        if (!anyMuted && !anySolo) {
            JOptionPane.showMessageDialog(this, "Nessun canale in Mute o Solo.", "Mixer", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        int c = JOptionPane.showConfirmDialog(this,
                "Rimuovere definitivamente dal MIDI tutti gli eventi dei canali mutati"
                        + (anySolo ? " (tutti tranne i canali in Solo)" : "") + "?",
                "Elimina canali mutati", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (c != JOptionPane.YES_OPTION) {
            return;
        }
        int removed = model.removeMutedChannels(channelMuted, channelSolo);
        for (int i = 0; i < 16; i++) {
            channelMuted[i] = false;
            channelSolo[i] = false;
        }
        markDirty("Rimossi " + removed + " eventi dai canali mutati.");
        refreshAllViews();
        restartPlaybackIfPlaying();
    }

    // ==================== Tab 2: Tempo & Metadata ====================

    private JPanel buildTempoMetaTab() {
        JPanel tempoPanel = new JPanel(new BorderLayout(6, 6));
        tempoPanel.setBorder(BorderFactory.createTitledBorder("Tempo (BPM — Meta FF 51)"));

        JPanel tBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        tBar.add(new JLabel("Imposta BPM iniziale / scala tutti:"));
        spTargetBpm.setPreferredSize(new Dimension(78, 24));
        tBar.add(spTargetBpm);
        JButton btnScaleBpm = new JButton("Scala tutti i BPM");
        btnScaleBpm.addActionListener(e -> {
            double cur = model.getInitialBpm();
            double target = ((Number) spTargetBpm.getValue()).doubleValue();
            if (cur > 0 && target > 0) {
                model.scaleAllTempos(target / cur);
                markDirty(String.format(Locale.US, "Tempo scalato a %.1f BPM.", target));
                refreshAllViews();
                restartPlaybackIfPlaying();
            }
        });
        tBar.add(btnScaleBpm);

        JButton btnAddTempo = new JButton("+ Aggiungi cambio Tempo");
        btnAddTempo.addActionListener(e -> addOrEditTempoDialog(null));
        tBar.add(btnAddTempo);

        JButton btnEditTempo = new JButton("Modifica");
        btnEditTempo.addActionListener(e -> {
            int r = tempoTable.getSelectedRow();
            if (r >= 0) addOrEditTempoDialog(tempoTableModel.getItem(r));
        });
        tBar.add(btnEditTempo);

        JButton btnDelTempo = new JButton("Elimina");
        btnDelTempo.addActionListener(e -> {
            int r = tempoTable.getSelectedRow();
            if (r >= 0) {
                model.removeEvent(tempoTableModel.getItem(r));
                markDirty("Cambio tempo eliminato.");
                refreshAllViews();
                restartPlaybackIfPlaying();
            }
        });
        tBar.add(btnDelTempo);
        tempoPanel.add(tBar, BorderLayout.NORTH);

        tempoTable.setRowHeight(22);
        tempoTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        tempoTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && tempoTable.getSelectedRow() >= 0) {
                    addOrEditTempoDialog(tempoTableModel.getItem(tempoTable.getSelectedRow()));
                }
            }
        });
        tempoPanel.add(new JScrollPane(tempoTable), BorderLayout.CENTER);

        // Metadata panel
        JPanel metaPanel = new JPanel(new BorderLayout(6, 6));
        metaPanel.setBorder(BorderFactory.createTitledBorder("Metadati (Track Name, Copyright, Time/Key Signature, Marker)"));
        JPanel mBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        JButton btnAddMeta = new JButton("+ Aggiungi metadato");
        btnAddMeta.addActionListener(e -> openEventEditorDialog(null, 0xFF));
        JButton btnEditMeta = new JButton("Modifica");
        btnEditMeta.addActionListener(e -> {
            int r = metaTable.getSelectedRow();
            if (r >= 0) openEventEditorDialog(metaTableModel.getItem(r), 0xFF);
        });
        JButton btnDelMeta = new JButton("Elimina");
        btnDelMeta.addActionListener(e -> {
            int r = metaTable.getSelectedRow();
            if (r >= 0) {
                model.removeEvent(metaTableModel.getItem(r));
                markDirty("Metadato eliminato.");
                refreshAllViews();
            }
        });
        mBar.add(btnAddMeta);
        mBar.add(btnEditMeta);
        mBar.add(btnDelMeta);
        metaPanel.add(mBar, BorderLayout.NORTH);

        metaTable.setRowHeight(22);
        metaTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        metaTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && metaTable.getSelectedRow() >= 0) {
                    openEventEditorDialog(metaTableModel.getItem(metaTable.getSelectedRow()), 0xFF);
                }
            }
        });
        metaPanel.add(new JScrollPane(metaTable), BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tempoPanel, metaPanel);
        split.setResizeWeight(0.45);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        wrap.add(split, BorderLayout.CENTER);
        return wrap;
    }

    private void addOrEditTempoDialog(MidiEditorModel.MidiEventItem existing) {
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.insets = new Insets(4, 4, 4, 4);
        g.anchor = GridBagConstraints.WEST;

        JSpinner spTrack = new JSpinner(new SpinnerNumberModel(
                existing != null ? existing.trackIndex : 0, 0, Math.max(0, model.getTrackCount() - 1), 1));
        JSpinner spTick = new JSpinner(new SpinnerNumberModel(
                existing != null ? (long) existing.tick : getCurrentPlayheadTick(), 0L, MidiEditorModel.MAX_TICK, 120L));
        JSpinner spBpm = new JSpinner(new SpinnerNumberModel(
                existing != null ? existing.getTempoBpm() : model.getInitialBpm(), 20.0, 300.0, 1.0));

        g.gridx = 0; g.gridy = 0; form.add(new JLabel("Traccia:"), g);
        g.gridx = 1; form.add(spTrack, g);
        g.gridx = 0; g.gridy = 1; form.add(new JLabel("Tick:"), g);
        g.gridx = 1; form.add(spTick, g);
        g.gridx = 0; g.gridy = 2; form.add(new JLabel("BPM:"), g);
        g.gridx = 1; form.add(spBpm, g);

        int res = JOptionPane.showConfirmDialog(this, form,
                existing == null ? "Aggiungi cambio Tempo (BPM)" : "Modifica Tempo (BPM)",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (res != JOptionPane.OK_OPTION) {
            return;
        }
        int trk = ((Number) spTrack.getValue()).intValue();
        long tk = ((Number) spTick.getValue()).longValue();
        double bpm = ((Number) spBpm.getValue()).doubleValue();
        if (existing == null) {
            model.addTempoEvent(trk, tk, bpm);
            markDirty(String.format(Locale.US, "Aggiunto Tempo %.1f BPM a tick %d.", bpm, tk));
        } else {
            existing.tick = MidiEditorModel.clampTick(tk);
            existing.setTempoBpm(bpm);
            model.moveEventToTrack(existing, trk);
            markDirty(String.format(Locale.US, "Tempo aggiornato a %.1f BPM.", bpm));
        }
        refreshAllViews();
        restartPlaybackIfPlaying();
    }

    // ==================== Tab 3: Chords Editor ====================

    private JPanel buildChordsTab() {
        JPanel p = new JPanel(new BorderLayout(6, 6));
        p.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));

        JPanel bar1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        JButton btnAddChord = new JButton("+ Aggiungi accordo");
        btnAddChord.addActionListener(e -> addOrEditChordDialog(null));
        JButton btnEditChord = new JButton("Modifica");
        btnEditChord.addActionListener(e -> {
            int r = chordTable.getSelectedRow();
            if (r >= 0) addOrEditChordDialog(chordTableModel.getItem(r));
        });
        JButton btnDelChord = new JButton("Elimina");
        btnDelChord.addActionListener(e -> deleteSelectedChords());
        JButton btnClearChords = new JButton("Rimuovi tutti");
        btnClearChords.addActionListener(e -> {
            List<MidiEditorModel.MidiEventItem> all = model.getChordEvents();
            if (all.isEmpty()) return;
            int c = JOptionPane.showConfirmDialog(this,
                    "Eliminare tutti i " + all.size() + " accordi dal file MIDI?",
                    "Rimuovi accordi", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (c == JOptionPane.YES_OPTION) {
                for (int i = 0; i < all.size(); i++) {
                    model.removeEvent(all.get(i));
                }
                markDirty("Rimossi " + all.size() + " accordi.");
                refreshAllViews();
            }
        });
        bar1.add(btnAddChord);
        bar1.add(btnEditChord);
        bar1.add(btnDelChord);
        bar1.add(btnClearChords);

        JPanel bar2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        bar2.add(new JLabel("Trasponi accordi (±):"));
        spChordTranspose.setPreferredSize(new Dimension(56, 24));
        bar2.add(spChordTranspose);
        bar2.add(chkPreferFlats);
        JButton btnTrChords = new JButton("Trasponi");
        btnTrChords.addActionListener(e -> {
            int semi = ((Number) spChordTranspose.getValue()).intValue();
            if (semi == 0) return;
            int n = model.transposeAllChords(semi, chkPreferFlats.isSelected());
            spChordTranspose.setValue(0);
            markDirty("Trasposti " + n + " accordi di " + (semi > 0 ? "+" : "") + semi + " semitoni.");
            refreshAllViews();
        });
        bar2.add(btnTrChords);
        bar2.add(new JLabel(" | Converti formato:"));
        bar2.add(cmbChordTargetFmt);
        JButton btnConvChords = new JButton("Converti tutti");
        btnConvChords.addActionListener(e -> {
            MidiEditorModel.ChordFormat fmt = (MidiEditorModel.ChordFormat) cmbChordTargetFmt.getSelectedItem();
            if (fmt == null) return;
            int n = model.convertAllChordsFormat(fmt);
            markDirty("Convertiti " + n + " accordi in " + fmt.label + ".");
            refreshAllViews();
        });
        bar2.add(btnConvChords);

        JPanel north = new JPanel(new BorderLayout(0, 2));
        north.add(bar1, BorderLayout.NORTH);
        north.add(bar2, BorderLayout.SOUTH);
        p.add(north, BorderLayout.NORTH);

        chordTable.setRowHeight(23);
        chordTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        chordTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && chordTable.getSelectedRow() >= 0) {
                    addOrEditChordDialog(chordTableModel.getItem(chordTable.getSelectedRow()));
                }
            }
        });
        chordTable.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_DELETE) {
                    deleteSelectedChords();
                }
            }
        });
        p.add(new JScrollPane(chordTable), BorderLayout.CENTER);
        return p;
    }

    private void deleteSelectedChords() {
        int[] rows = chordTable.getSelectedRows();
        if (rows == null || rows.length == 0) {
            return;
        }
        List<MidiEditorModel.MidiEventItem> toRemove = new ArrayList<MidiEditorModel.MidiEventItem>(rows.length);
        for (int i = 0; i < rows.length; i++) {
            toRemove.add(chordTableModel.getItem(rows[i]));
        }
        for (int i = 0; i < toRemove.size(); i++) {
            model.removeEvent(toRemove.get(i));
        }
        markDirty("Eliminati " + toRemove.size() + " accordi.");
        refreshAllViews();
    }

    private void addOrEditChordDialog(MidiEditorModel.MidiEventItem existing) {
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.insets = new Insets(4, 4, 4, 4);
        g.anchor = GridBagConstraints.WEST;
        g.fill = GridBagConstraints.HORIZONTAL;

        JSpinner spTrack = new JSpinner(new SpinnerNumberModel(
                existing != null ? existing.trackIndex : 0, 0, Math.max(0, model.getTrackCount() - 1), 1));
        JSpinner spTick = new JSpinner(new SpinnerNumberModel(
                existing != null ? (long) existing.tick : getCurrentPlayheadTick(), 0L, MidiEditorModel.MAX_TICK, 120L));
        JComboBox<MidiEditorModel.ChordFormat> cmbFmt =
                new JComboBox<MidiEditorModel.ChordFormat>(MidiEditorModel.ChordFormat.values());
        if (existing != null) {
            cmbFmt.setSelectedItem(MidiEditorModel.getChordFormat(existing));
        }

        // Quick chord builder + free text field
        JComboBox<String> cmbRoot = new JComboBox<String>(new String[]{
                "C", "C#", "Db", "D", "D#", "Eb", "E", "F", "F#", "Gb", "G", "G#", "Ab", "A", "A#", "Bb", "B"
        });
        JComboBox<String> cmbQual = new JComboBox<String>(new String[]{
                "", "m", "7", "maj7", "m7", "m7b5", "dim", "dim7", "aug", "sus2", "sus4", "7sus4", "6", "m6", "9", "add9"
        });
        JComboBox<String> cmbBass = new JComboBox<String>(new String[]{
                "(nessuno)", "C", "C#", "Db", "D", "D#", "Eb", "E", "F", "F#", "Gb", "G", "G#", "Ab", "A", "A#", "Bb", "B"
        });
        JTextField txtChord = new JTextField(existing != null ? MidiEditorModel.getChordText(existing) : "C", 18);

        Runnable syncFromBuilder = () -> {
            String r = (String) cmbRoot.getSelectedItem();
            String q = (String) cmbQual.getSelectedItem();
            String b = (String) cmbBass.getSelectedItem();
            String sym = (r != null ? r : "C") + (q != null ? q : "");
            if (b != null && !"(nessuno)".equals(b)) {
                sym += "/" + b;
            }
            txtChord.setText(sym);
        };
        cmbRoot.addActionListener(e -> syncFromBuilder.run());
        cmbQual.addActionListener(e -> syncFromBuilder.run());
        cmbBass.addActionListener(e -> syncFromBuilder.run());

        g.gridx = 0; g.gridy = 0; form.add(new JLabel("Traccia:"), g);
        g.gridx = 1; form.add(spTrack, g);
        g.gridx = 0; g.gridy = 1; form.add(new JLabel("Tick:"), g);
        g.gridx = 1; form.add(spTick, g);
        g.gridx = 0; g.gridy = 2; form.add(new JLabel("Formato:"), g);
        g.gridx = 1; form.add(cmbFmt, g);
        g.gridx = 0; g.gridy = 3; form.add(new JLabel("Componi rapido:"), g);
        JPanel builder = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        builder.add(cmbRoot);
        builder.add(cmbQual);
        builder.add(new JLabel("/"));
        builder.add(cmbBass);
        g.gridx = 1; form.add(builder, g);
        g.gridx = 0; g.gridy = 4; form.add(new JLabel("Simbolo accordo:"), g);
        g.gridx = 1; form.add(txtChord, g);

        int res = JOptionPane.showConfirmDialog(this, form,
                existing == null ? "Aggiungi accordo" : "Modifica accordo",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (res != JOptionPane.OK_OPTION) {
            return;
        }
        String sym = txtChord.getText().trim();
        if (sym.isEmpty()) {
            return;
        }
        int trk = ((Number) spTrack.getValue()).intValue();
        long tk = ((Number) spTick.getValue()).longValue();
        MidiEditorModel.ChordFormat fmt = (MidiEditorModel.ChordFormat) cmbFmt.getSelectedItem();
        if (existing == null) {
            model.addChordEvent(trk, tk, sym, fmt);
            markDirty("Aggiunto accordo " + sym + " a tick " + tk + ".");
        } else {
            existing.tick = MidiEditorModel.clampTick(tk);
            MidiEditorModel.setChordEventData(existing, sym, fmt);
            model.moveEventToTrack(existing, trk);
            markDirty("Accordo aggiornato: " + sym + ".");
        }
        refreshAllViews();
    }

    // ==================== Tab 4: Full Event List ====================

    private JPanel buildEventListTab() {
        JPanel p = new JPanel(new BorderLayout(6, 6));
        p.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));

        JPanel filterBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        cmbFilterChannel.addItem("Tutti i canali");
        cmbFilterChannel.addItem("Meta / SysEx");
        for (int ch = 1; ch <= 16; ch++) {
            cmbFilterChannel.addItem("Ch " + ch + (ch == 10 ? " (Drums)" : ""));
        }
        cmbFilterTrack.addActionListener(e -> eventTableModel.reload());
        cmbFilterChannel.addActionListener(e -> eventTableModel.reload());
        cmbFilterKind.addActionListener(e -> eventTableModel.reload());
        txtEventSearch.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { eventTableModel.reload(); }
            @Override public void removeUpdate(DocumentEvent e) { eventTableModel.reload(); }
            @Override public void changedUpdate(DocumentEvent e) { eventTableModel.reload(); }
        });

        filterBar.add(new JLabel("Traccia:"));
        filterBar.add(cmbFilterTrack);
        filterBar.add(new JLabel("Canale:"));
        filterBar.add(cmbFilterChannel);
        filterBar.add(new JLabel("Tipo:"));
        filterBar.add(cmbFilterKind);
        filterBar.add(new JLabel("Cerca:"));
        filterBar.add(txtEventSearch);
        p.add(filterBar, BorderLayout.NORTH);

        eventTable.setRowHeight(21);
        eventTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        eventTable.getColumnModel().getColumn(0).setPreferredWidth(50);
        eventTable.getColumnModel().getColumn(1).setPreferredWidth(55);
        eventTable.getColumnModel().getColumn(2).setPreferredWidth(70);
        eventTable.getColumnModel().getColumn(3).setPreferredWidth(75);
        eventTable.getColumnModel().getColumn(4).setPreferredWidth(80);
        eventTable.getColumnModel().getColumn(5).setPreferredWidth(55);
        eventTable.getColumnModel().getColumn(6).setPreferredWidth(180);
        eventTable.getColumnModel().getColumn(7).setPreferredWidth(320);

        eventTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && eventTable.getSelectedRow() >= 0) {
                    openEventEditorDialog(eventTableModel.getItem(eventTable.getSelectedRow()), -1);
                }
            }
        });
        eventTable.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_DELETE) {
                    deleteSelectedEvents();
                }
            }
        });
        p.add(new JScrollPane(eventTable), BorderLayout.CENTER);

        JPanel south = new JPanel(new BorderLayout());
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        JButton btnAddEv = new JButton("+ Aggiungi evento");
        btnAddEv.addActionListener(e -> openEventEditorDialog(null, -1));
        JButton btnEditEv = new JButton("Modifica");
        btnEditEv.addActionListener(e -> {
            int r = eventTable.getSelectedRow();
            if (r >= 0) openEventEditorDialog(eventTableModel.getItem(r), -1);
        });
        JButton btnDupEv = new JButton("Duplica");
        btnDupEv.addActionListener(e -> duplicateSelectedEvents());
        JButton btnDelEv = new JButton("Elimina");
        btnDelEv.addActionListener(e -> deleteSelectedEvents());
        btns.add(btnAddEv);
        btns.add(btnEditEv);
        btns.add(btnDupEv);
        btns.add(btnDelEv);
        south.add(btns, BorderLayout.WEST);
        south.add(eventCountLabel, BorderLayout.EAST);
        p.add(south, BorderLayout.SOUTH);
        return p;
    }

    private void duplicateSelectedEvents() {
        int[] rows = eventTable.getSelectedRows();
        if (rows == null || rows.length == 0) {
            return;
        }
        for (int i = 0; i < rows.length; i++) {
            MidiEditorModel.MidiEventItem src = eventTableModel.getItem(rows[i]);
            MidiEditorModel.MidiEventItem copy = src.copy(model.allocateEventId());
            copy.orderHint = model.allocateOrderHint();
            model.addEvent(copy);
        }
        markDirty("Duplicati " + rows.length + " eventi.");
        refreshAllViews();
    }

    private void deleteSelectedEvents() {
        int[] rows = eventTable.getSelectedRows();
        if (rows == null || rows.length == 0) {
            return;
        }
        List<MidiEditorModel.MidiEventItem> toRemove = new ArrayList<MidiEditorModel.MidiEventItem>(rows.length);
        for (int i = 0; i < rows.length; i++) {
            toRemove.add(eventTableModel.getItem(rows[i]));
        }
        for (int i = 0; i < toRemove.size(); i++) {
            model.removeEvent(toRemove.get(i));
        }
        markDirty("Eliminati " + toRemove.size() + " eventi MIDI.");
        refreshAllViews();
        restartPlaybackIfPlaying();
    }

    private void openEventEditorDialog(MidiEditorModel.MidiEventItem existing, int preferredStatus) {
        String[] typeOptions = {
            "Note On (0x90)", "Note Off (0x80)", "Control Change (0xB0)",
            "Program Change (0xC0)", "Pitch Bend (0xE0)", "Channel Aftertouch (0xD0)",
            "Poly Aftertouch (0xA0)", "Meta: Lyric (FF 05)", "Meta: Text (FF 01)",
            "Meta: Track Name (FF 03)", "Meta: Copyright (FF 02)", "Meta: Marker (FF 06)",
            "Meta: Set Tempo BPM (FF 51)", "Meta: Generico (hex)", "SysEx (F0 ... F7 hex)"
        };
        JComboBox<String> cmbType = new JComboBox<String>(typeOptions);
        JSpinner spTrack = new JSpinner(new SpinnerNumberModel(
                existing != null ? existing.trackIndex : 0, 0, Math.max(0, model.getTrackCount() - 1), 1));
        JSpinner spTick = new JSpinner(new SpinnerNumberModel(
                existing != null ? (long) existing.tick : getCurrentPlayheadTick(), 0L, MidiEditorModel.MAX_TICK, 120L));
        JSpinner spCh = new JSpinner(new SpinnerNumberModel(
                existing != null && existing.isChannelEvent() ? existing.getChannel() + 1 : 1, 1, 16, 1));
        JSpinner spData1 = new JSpinner(new SpinnerNumberModel(
                existing != null ? existing.data1 : 60, 0, 127, 1));
        JSpinner spData2 = new JSpinner(new SpinnerNumberModel(
                existing != null ? existing.data2 : 100, 0, 127, 1));
        JSpinner spMetaType = new JSpinner(new SpinnerNumberModel(
                existing != null && existing.status == 0xFF ? existing.metaType : 0x01, 0, 127, 1));
        JTextField txtPayload = new JTextField(26);
        String initialTextPayloadDisplay = null;

        if (existing != null) {
            if (existing.status == 0xFF) {
                switch (existing.metaType) {
                    case 0x05:
                        cmbType.setSelectedIndex(7);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtPayload.setText(initialTextPayloadDisplay);
                        break;
                    case 0x01:
                        cmbType.setSelectedIndex(8);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtPayload.setText(initialTextPayloadDisplay);
                        break;
                    case 0x03:
                        cmbType.setSelectedIndex(9);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtPayload.setText(initialTextPayloadDisplay);
                        break;
                    case 0x02:
                        cmbType.setSelectedIndex(10);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtPayload.setText(initialTextPayloadDisplay);
                        break;
                    case 0x06:
                        cmbType.setSelectedIndex(11);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtPayload.setText(initialTextPayloadDisplay);
                        break;
                    case 0x51: cmbType.setSelectedIndex(12); txtPayload.setText(String.format(Locale.US, "%.2f", existing.getTempoBpm())); break;
                    default: cmbType.setSelectedIndex(13); txtPayload.setText(MidiEditorModel.bytesToHex(existing.payload, 0)); break;
                }
            } else if (existing.status == 0xF0 || existing.status == 0xF7) {
                cmbType.setSelectedIndex(14);
                txtPayload.setText(MidiEditorModel.bytesToHex(existing.payload, 0));
            } else {
                int hi = existing.status & 0xF0;
                if (hi == 0x90) cmbType.setSelectedIndex(0);
                else if (hi == 0x80) cmbType.setSelectedIndex(1);
                else if (hi == 0xB0) cmbType.setSelectedIndex(2);
                else if (hi == 0xC0) cmbType.setSelectedIndex(3);
                else if (hi == 0xE0) cmbType.setSelectedIndex(4);
                else if (hi == 0xD0) cmbType.setSelectedIndex(5);
                else if (hi == 0xA0) cmbType.setSelectedIndex(6);
            }
        } else if (preferredStatus == 0xFF) {
            cmbType.setSelectedIndex(9); // Track Name
        }

        JLabel lblD1 = new JLabel("Data 1 (Nota / CC / PC):");
        JLabel lblD2 = new JLabel("Data 2 (Vel / Valore):");
        JLabel lblMeta = new JLabel("Meta Type (0-127):");
        JLabel lblPay = new JLabel("Testo / BPM / Hex:");

        Runnable updateFields = () -> {
            int idx = cmbType.getSelectedIndex();
            boolean isChan = idx <= 6;
            boolean hasD2 = (idx == 0 || idx == 1 || idx == 2 || idx == 4 || idx == 6);
            boolean isGenericMeta = (idx == 13);
            boolean hasPayload = idx >= 7;
            spCh.setEnabled(isChan);
            spData1.setEnabled(isChan);
            spData2.setEnabled(hasD2);
            spMetaType.setEnabled(isGenericMeta);
            txtPayload.setEnabled(hasPayload);
            if (idx == 12) lblPay.setText("BPM (20-300):");
            else if (idx == 13 || idx == 14) lblPay.setText("Byte Hex (es. 00 20 24 ... F7):");
            else lblPay.setText("Testo:");
        };
        cmbType.addActionListener(e -> updateFields.run());
        updateFields.run();

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.insets = new Insets(4, 4, 4, 4);
        g.anchor = GridBagConstraints.WEST;
        g.fill = GridBagConstraints.HORIZONTAL;

        int row = 0;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Tipo evento:"), g);
        g.gridx = 1; form.add(cmbType, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Traccia:"), g);
        g.gridx = 1; form.add(spTrack, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Tick:"), g);
        g.gridx = 1; form.add(spTick, g); row++;
        g.gridx = 0; g.gridy = row; form.add(new JLabel("Canale (1-16):"), g);
        g.gridx = 1; form.add(spCh, g); row++;
        g.gridx = 0; g.gridy = row; form.add(lblD1, g);
        g.gridx = 1; form.add(spData1, g); row++;
        g.gridx = 0; g.gridy = row; form.add(lblD2, g);
        g.gridx = 1; form.add(spData2, g); row++;
        g.gridx = 0; g.gridy = row; form.add(lblMeta, g);
        g.gridx = 1; form.add(spMetaType, g); row++;
        g.gridx = 0; g.gridy = row; form.add(lblPay, g);
        g.gridx = 1; form.add(txtPayload, g);

        int res = JOptionPane.showConfirmDialog(this, form,
                existing == null ? "Aggiungi evento MIDI" : "Modifica evento MIDI",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (res != JOptionPane.OK_OPTION) {
            return;
        }
        try {
            int idx = cmbType.getSelectedIndex();
            int trk = ((Number) spTrack.getValue()).intValue();
            long tk = MidiEditorModel.clampTick(((Number) spTick.getValue()).longValue());
            int ch = (((Number) spCh.getValue()).intValue() - 1) & 0x0F;
            int d1 = MidiEditorModel.clamp7(((Number) spData1.getValue()).intValue());
            int d2 = MidiEditorModel.clamp7(((Number) spData2.getValue()).intValue());

            MidiEditorModel.MidiEventItem staged = new MidiEditorModel.MidiEventItem();
            staged.tick = tk;
            if (idx <= 6) {
                int[] baseStatus = {0x90, 0x80, 0xB0, 0xC0, 0xE0, 0xD0, 0xA0};
                staged.status = baseStatus[idx] | ch;
                staged.metaType = 0;
                staged.data1 = d1;
                staged.data2 = d2;
                staged.payload = null;
            } else if (idx <= 11) {
                int[] metaTypes = {0x05, 0x01, 0x03, 0x02, 0x06};
                staged.status = 0xFF;
                staged.metaType = metaTypes[idx - 7];
                if (existing != null && existing.status == 0xFF && existing.payload != null
                        && initialTextPayloadDisplay != null
                        && initialTextPayloadDisplay.equals(txtPayload.getText())) {
                    staged.payload = Arrays.copyOf(existing.payload, existing.payload.length);
                } else {
                    staged.payload = unescapeCrLfFromField(txtPayload.getText()).getBytes(MidiEditorModel.MIDI_CHARSET);
                }
            } else if (idx == 12) {
                double bpm = Double.parseDouble(txtPayload.getText().trim().replace(',', '.'));
                if (Double.isNaN(bpm) || Double.isInfinite(bpm) || bpm <= 0.0) {
                    throw new IllegalArgumentException("BPM deve essere un numero positivo.");
                }
                staged.setTempoBpm(bpm);
            } else if (idx == 13) {
                int mt = ((Number) spMetaType.getValue()).intValue() & 0x7F;
                if (mt == 0x2F) {
                    throw new IllegalArgumentException("End of Track (0x2F) viene gestito automaticamente.");
                }
                staged.status = 0xFF;
                staged.metaType = mt;
                staged.payload = MidiEditorModel.parseHexBytes(txtPayload.getText());
            } else {
                byte[] pay = MidiEditorModel.parseHexBytes(txtPayload.getText());
                boolean wasSysEx = (existing != null && (existing.status == 0xF0 || existing.status == 0xF7));
                int sysexStatus = wasSysEx ? existing.status : 0xF0;
                boolean shouldAutoTerminate = !wasSysEx
                        || (existing.status == 0xF0 && existing.payload != null && existing.payload.length > 0
                                && (existing.payload[existing.payload.length - 1] & 0xFF) == 0xF7);
                if (shouldAutoTerminate && (pay.length == 0 || (pay[pay.length - 1] & 0xFF) != 0xF7)) {
                    byte[] withEnd = new byte[pay.length + 1];
                    System.arraycopy(pay, 0, withEnd, 0, pay.length);
                    withEnd[pay.length] = (byte) 0xF7;
                    pay = withEnd;
                }
                staged.status = sysexStatus;
                staged.metaType = 0;
                staged.payload = pay;
            }

            if (existing == null) {
                staged.trackIndex = trk;
                model.addEvent(staged);
                markDirty("Aggiunto nuovo evento MIDI.");
            } else {
                existing.tick = staged.tick;
                existing.status = staged.status;
                existing.metaType = staged.metaType;
                existing.data1 = staged.data1;
                existing.data2 = staged.data2;
                existing.payload = staged.payload;
                model.moveEventToTrack(existing, trk);
                markDirty("Evento MIDI aggiornato.");
            }
            refreshAllViews();
            restartPlaybackIfPlaying();
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Valore non valido: " + ex.getMessage(),
                    "Errore evento MIDI", JOptionPane.ERROR_MESSAGE);
        }
    }

    private static String escapeCrLfForField(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "";
        }
        String s = new String(payload, MidiEditorModel.MIDI_CHARSET);
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\n') {
                sb.append("\\n");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescapeCrLfFromField(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                char next = text.charAt(i + 1);
                if (next == 'r') {
                    sb.append('\r');
                    i++;
                    continue;
                } else if (next == 'n') {
                    sb.append('\n');
                    i++;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    // ==================== Playback ====================

    private void togglePlayStop() {
        if (sequencer != null && sequencer.isRunning()) {
            stopPlayback();
        } else {
            startPlayback(getCurrentPlayheadTick());
        }
    }

    private long getCurrentPlayheadTick() {
        if (sequencer != null && sequencer.isOpen()) {
            return sequencer.getTickPosition();
        }
        long maxT = Math.max(1L, model.getMaxTick());
        return (long) ((posSlider.getValue() / 1000.0) * maxT);
    }

    private void seekToTick(long tick) {
        long maxT = Math.max(1L, model.getMaxTick());
        long clamped = Math.max(0L, Math.min(maxT, tick));
        if (sequencer != null && sequencer.isOpen()) {
            sequencer.setTickPosition(clamped);
        }
        updatingSlider = true;
        posSlider.setValue((int) Math.round((clamped * 1000.0) / maxT));
        updatingSlider = false;
        posLabel.setText(model.formatMeasureBeat(clamped) + " (tick " + clamped + ")");
    }

    private void restartPlaybackIfPlaying() {
        if (sequencer != null && sequencer.isRunning()) {
            long pos = sequencer.getTickPosition();
            stopPlayback();
            startPlayback(pos);
        }
    }

    private byte[] buildPlaybackSmfBytes() {
        boolean anyMuteOrSolo = false;
        for (int i = 0; i < 16; i++) {
            if (channelMuted[i] || channelSolo[i]) {
                anyMuteOrSolo = true;
                break;
            }
        }
        byte[] rawSmf = model.toSmfBytes();
        if (!anyMuteOrSolo) {
            return rawSmf;
        }
        MidiEditorModel clone = MidiEditorModel.parse(rawSmf);
        clone.removeMutedChannels(channelMuted, channelSolo);
        return clone.toSmfBytes();
    }

    private void startPlayback(long startTick) {
        try {
            stopPlayback();
            byte[] smf = buildPlaybackSmfBytes();
            Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(smf));
            sequencer = MidiSystem.getSequencer();
            sequencer.open();
            sequencer.setSequence(seq);
            sequencer.setTickPosition(Math.max(0L, Math.min(seq.getTickLength(), startTick)));
            sequencer.start();
            btnPlayStop.setText("Stop");

            playTimer = new Timer(60, e -> {
                if (sequencer == null || !sequencer.isRunning()) {
                    stopPlayback();
                    return;
                }
                long tk = sequencer.getTickPosition();
                long maxT = Math.max(1L, sequencer.getTickLength());
                updatingSlider = true;
                posSlider.setValue((int) Math.round((tk * 1000.0) / maxT));
                updatingSlider = false;
                posLabel.setText(model.formatMeasureBeat(tk) + " (tick " + tk + ")");
            });
            playTimer.start();
        } catch (Exception ex) {
            stopPlayback();
            JOptionPane.showMessageDialog(this,
                    "Impossibile avviare la riproduzione MIDI: " + ex.getMessage(),
                    "Audio MIDI", JOptionPane.WARNING_MESSAGE);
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
                if (sequencer.isOpen()) {
                    sequencer.close();
                }
            } catch (Exception ignored) {
            }
            sequencer = null;
        }
        btnPlayStop.setText("Play");
    }

    // ==================== Refresh & Save ====================

    private void refreshAllViews() {
        int totalEvents = model.getAllEvents().size();
        double bpm = model.getInitialBpm();
        infoLabel.setText(String.format(Locale.US,
                "Formato SMF %d | Tracce: %d | Division: %d PPQ | Tempo iniziale: %.1f BPM | Eventi: %d | Accordi: %d%s",
                model.getSmfFormat(), model.getTrackCount(), model.getDivision(), bpm, totalEvents,
                model.getChordEvents().size(), model.isRiffMidi() ? " [RIFF-MIDI]" : ""));
        spTargetBpm.setValue(Math.max(20.0, Math.min(300.0, Math.round(bpm * 10.0) / 10.0)));

        // Rebuild track filter choices preserving selection
        int prevTrackSel = cmbFilterTrack.getSelectedIndex();
        cmbFilterTrack.removeAllItems();
        cmbFilterTrack.addItem("Tutte le tracce");
        for (int t = 0; t < model.getTrackCount(); t++) {
            cmbFilterTrack.addItem("Trk " + t + " (" + model.getTrackName(t) + ")");
        }
        if (prevTrackSel >= 0 && prevTrackSel < cmbFilterTrack.getItemCount()) {
            cmbFilterTrack.setSelectedIndex(prevTrackSel);
        }

        mixerTableModel.reload();
        tempoTableModel.reload();
        metaTableModel.reload();
        chordTableModel.reload();
        eventTableModel.reload();
    }

    private void markDirty(String msg) {
        dirty = true;
        statusLabel.setText(msg + " (clicca 'Applica' per confermare in memoria)");
        statusLabel.setForeground(new Color(160, 80, 0));
    }

    private void commitActiveTableEdits() {
        if (mixerTable != null && mixerTable.isEditing() && mixerTable.getCellEditor() != null) {
            mixerTable.getCellEditor().stopCellEditing();
        }
    }

    private void applyChanges() {
        commitActiveTableEdits();
        stopPlayback();
        try {
            byte[] updated = model.toFileBytes();
            boolean ok = (saveCallback == null) || saveCallback.onSave(updated);
            if (ok) {
                dirty = false;
                statusLabel.setText("Modifiche applicate in memoria (usa 'Elabora/Salva' per scrivere su disco).");
                statusLabel.setForeground(new Color(0, 120, 0));
            }
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Errore durante l'applicazione delle modifiche: " + ex.getMessage(),
                    "Errore", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void attemptClose() {
        commitActiveTableEdits();
        if (dirty) {
            int c = JOptionPane.showConfirmDialog(this,
                    "Ci sono modifiche non applicate nell'Editor MIDI.\nVuoi chiudere senza applicarle?",
                    "Chiudi Editor MIDI", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (c != JOptionPane.YES_OPTION) {
                return;
            }
        }
        stopPlayback();
        dispose();
    }

    // ==================== Table Models ====================

    private final class MixerTableModel extends AbstractTableModel {
        private final String[] COLS = {
            "Ch", "Nome / Traccia", "Note", "Strumento (GM)", "Volume", "Pan", "Reverb", "Chorus", "Trasponi", "Mute", "Solo"
        };
        private List<MidiEditorModel.ChannelSummary> rows = new ArrayList<MidiEditorModel.ChannelSummary>();

        void reload() {
            List<MidiEditorModel.ChannelSummary> all = model.analyzeChannels();
            rows = new ArrayList<MidiEditorModel.ChannelSummary>();
            boolean onlyActive = chkOnlyActiveChannels.isSelected();
            for (int i = 0; i < all.size(); i++) {
                MidiEditorModel.ChannelSummary cs = all.get(i);
                if (!onlyActive || cs.active) {
                    rows.add(cs);
                }
            }
            if (rows.isEmpty()) {
                rows.addAll(all);
            }
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }

        @Override
        public Class<?> getColumnClass(int c) {
            if (c == 9 || c == 10) return Boolean.class;
            if (c == 0 || c == 2 || c == 4 || c == 5 || c == 6 || c == 7 || c == 8) return Integer.class;
            return String.class;
        }

        @Override
        public boolean isCellEditable(int r, int c) {
            MidiEditorModel.ChannelSummary cs = rows.get(r);
            if (c == 3 && cs.channel == 9) return false;
            if (c == 8 && cs.channel == 9) return false;
            return c >= 3;
        }

        @Override
        public Object getValueAt(int r, int c) {
            MidiEditorModel.ChannelSummary cs = rows.get(r);
            switch (c) {
                case 0: return cs.channel + 1;
                case 1: return cs.label;
                case 2: return cs.noteCount;
                case 3:
                    if (cs.channel == 9) return "Batteria GM (Kit #" + cs.program + ")";
                    int p = MidiEditorModel.clamp7(cs.program);
                    return String.format("%03d - %s", p, MidiEditorModel.GM_INSTRUMENTS[p]);
                case 4: return cs.volume;
                case 5: return cs.pan;
                case 6: return cs.reverb;
                case 7: return cs.chorus;
                case 8: return 0;
                case 9: return channelMuted[cs.channel];
                case 10: return channelSolo[cs.channel];
                default: return "";
            }
        }

        @Override
        public void setValueAt(Object val, int r, int c) {
            if (r < 0 || r >= rows.size()) return;
            MidiEditorModel.ChannelSummary cs = rows.get(r);
            int ch = cs.channel;
            if (c == 9) {
                channelMuted[ch] = Boolean.TRUE.equals(val);
                fireTableCellUpdated(r, c);
                restartPlaybackIfPlaying();
                return;
            }
            if (c == 10) {
                channelSolo[ch] = Boolean.TRUE.equals(val);
                fireTableCellUpdated(r, c);
                restartPlaybackIfPlaying();
                return;
            }
            int prog = -1;
            int vol = -1;
            int pan = -1;
            int rev = -1;
            int cho = -1;
            int tr = 0;
            try {
                if (c == 3 && val != null) {
                    String s = val.toString().trim();
                    int dash = s.indexOf('-');
                    prog = MidiEditorModel.clamp7(Integer.parseInt((dash > 0 ? s.substring(0, dash) : s).trim()));
                } else if (c == 4) {
                    vol = MidiEditorModel.clamp7(Integer.parseInt(val.toString().trim()));
                } else if (c == 5) {
                    pan = MidiEditorModel.clamp7(Integer.parseInt(val.toString().trim()));
                } else if (c == 6) {
                    rev = MidiEditorModel.clamp7(Integer.parseInt(val.toString().trim()));
                } else if (c == 7) {
                    cho = MidiEditorModel.clamp7(Integer.parseInt(val.toString().trim()));
                } else if (c == 8) {
                    tr = Math.max(-24, Math.min(24, Integer.parseInt(val.toString().trim())));
                }
            } catch (NumberFormatException ignored) {
                return;
            }
            model.applyChannelSettings(ch, prog, vol, pan, rev, cho, tr);
            markDirty("Canale " + (ch + 1) + " aggiornato.");
            refreshAllViews();
            restartPlaybackIfPlaying();
        }
    }

    private final class TempoTableModel extends AbstractTableModel {
        private final String[] COLS = {"Traccia", "Tick", "Misura", "BPM", "µs / quarto"};
        private List<MidiEditorModel.MidiEventItem> rows = new ArrayList<MidiEditorModel.MidiEventItem>();

        void reload() {
            rows = model.getTempoEvents();
            fireTableDataChanged();
        }

        MidiEditorModel.MidiEventItem getItem(int r) { return rows.get(r); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }

        @Override
        public Object getValueAt(int r, int c) {
            MidiEditorModel.MidiEventItem ev = rows.get(r);
            switch (c) {
                case 0: return ev.trackIndex;
                case 1: return ev.tick;
                case 2: return model.formatMeasureBeat(ev.tick);
                case 3: return String.format(Locale.US, "%.2f", ev.getTempoBpm());
                case 4:
                    int us = ((ev.payload[0] & 0xFF) << 16) | ((ev.payload[1] & 0xFF) << 8) | (ev.payload[2] & 0xFF);
                    return us;
                default: return "";
            }
        }
    }

    private final class MetaTableModel extends AbstractTableModel {
        private final String[] COLS = {"Traccia", "Tick", "Misura", "Tipo Meta", "Valore"};
        private List<MidiEditorModel.MidiEventItem> rows = new ArrayList<MidiEditorModel.MidiEventItem>();

        void reload() {
            rows = new ArrayList<MidiEditorModel.MidiEventItem>();
            List<MidiEditorModel.MidiEventItem> all = model.getAllEvents();
            for (int i = 0; i < all.size(); i++) {
                MidiEditorModel.MidiEventItem ev = all.get(i);
                if (ev.status == 0xFF && (ev.metaType == 0x02 || ev.metaType == 0x03
                        || ev.metaType == 0x04 || ev.metaType == 0x06 || ev.metaType == 0x58 || ev.metaType == 0x59)) {
                    rows.add(ev);
                }
            }
            fireTableDataChanged();
        }

        MidiEditorModel.MidiEventItem getItem(int r) { return rows.get(r); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }

        @Override
        public Object getValueAt(int r, int c) {
            MidiEditorModel.MidiEventItem ev = rows.get(r);
            switch (c) {
                case 0: return ev.trackIndex;
                case 1: return ev.tick;
                case 2: return model.formatMeasureBeat(ev.tick);
                case 3: return String.format("FF %02X (%s)", ev.metaType, MidiEditorModel.metaTypeName(ev.metaType));
                case 4: return ev.formatDetail();
                default: return "";
            }
        }
    }

    private final class ChordTableModel extends AbstractTableModel {
        private final String[] COLS = {"#", "Traccia", "Tick", "Misura", "Formato", "Accordo"};
        private List<MidiEditorModel.MidiEventItem> rows = new ArrayList<MidiEditorModel.MidiEventItem>();

        void reload() {
            rows = model.getChordEvents();
            fireTableDataChanged();
        }

        MidiEditorModel.MidiEventItem getItem(int r) { return rows.get(r); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }

        @Override
        public Object getValueAt(int r, int c) {
            MidiEditorModel.MidiEventItem ev = rows.get(r);
            switch (c) {
                case 0: return r + 1;
                case 1: return ev.trackIndex;
                case 2: return ev.tick;
                case 3: return model.formatMeasureBeat(ev.tick);
                case 4: return MidiEditorModel.getChordFormat(ev).label;
                case 5: return MidiEditorModel.getChordText(ev);
                default: return "";
            }
        }
    }

    private final class EventListTableModel extends AbstractTableModel {
        private final String[] COLS = {"#", "Trk", "Tick", "Misura", "Tipo", "Ch", "Dati", "Dettaglio"};
        private List<MidiEditorModel.MidiEventItem> rows = new ArrayList<MidiEditorModel.MidiEventItem>();

        void reload() {
            List<MidiEditorModel.MidiEventItem> all = model.getAllEvents();
            rows = new ArrayList<MidiEditorModel.MidiEventItem>();
            int trkFilter = cmbFilterTrack.getSelectedIndex() - 1; // -1 = all
            int chSel = cmbFilterChannel.getSelectedIndex();       // 0=all, 1=meta/sysex, 2..17=ch0..15
            int kindSel = cmbFilterKind.getSelectedIndex();
            String q = txtEventSearch.getText().trim().toLowerCase(Locale.ROOT);

            for (int i = 0; i < all.size(); i++) {
                MidiEditorModel.MidiEventItem ev = all.get(i);
                if (trkFilter >= 0 && ev.trackIndex != trkFilter) {
                    continue;
                }
                if (chSel == 1 && ev.isChannelEvent()) {
                    continue;
                } else if (chSel >= 2 && (!ev.isChannelEvent() || ev.getChannel() != (chSel - 2))) {
                    continue;
                }
                MidiEditorModel.EventKind k = ev.getKind();
                if (kindSel == 1 && k != MidiEditorModel.EventKind.NOTE_ON && k != MidiEditorModel.EventKind.NOTE_OFF) continue;
                if (kindSel == 2 && k != MidiEditorModel.EventKind.CONTROL_CHANGE) continue;
                if (kindSel == 3 && k != MidiEditorModel.EventKind.PROGRAM_CHANGE) continue;
                if (kindSel == 4 && !(k == MidiEditorModel.EventKind.META && ev.metaType != 0x01 && ev.metaType != 0x05)) continue;
                if (kindSel == 5 && !(k == MidiEditorModel.EventKind.META && (ev.metaType == 0x01 || ev.metaType == 0x05))) continue;
                if (kindSel == 6 && k != MidiEditorModel.EventKind.SYSEX) continue;
                if (kindSel == 7 && k != MidiEditorModel.EventKind.PITCH_BEND
                        && k != MidiEditorModel.EventKind.CHANNEL_AFTERTOUCH
                        && k != MidiEditorModel.EventKind.POLY_AFTERTOUCH) continue;

                if (!q.isEmpty()) {
                    String hay = (k.label + " " + ev.formatDataSummary() + " " + ev.formatDetail()).toLowerCase(Locale.ROOT);
                    if (!hay.contains(q)) {
                        continue;
                    }
                }
                rows.add(ev);
            }
            eventCountLabel.setText("Mostrati: " + rows.size() + " / " + all.size() + " eventi");
            fireTableDataChanged();
        }

        MidiEditorModel.MidiEventItem getItem(int r) { return rows.get(r); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }

        @Override
        public Object getValueAt(int r, int c) {
            MidiEditorModel.MidiEventItem ev = rows.get(r);
            switch (c) {
                case 0: return r + 1;
                case 1: return ev.trackIndex;
                case 2: return ev.tick;
                case 3: return model.formatMeasureBeat(ev.tick);
                case 4: return ev.getKind().label;
                case 5: return ev.isChannelEvent() ? String.valueOf(ev.getChannel() + 1) : "-";
                case 6: return ev.formatDataSummary();
                case 7: return ev.formatDetail();
                default: return "";
            }
        }
    }
}
