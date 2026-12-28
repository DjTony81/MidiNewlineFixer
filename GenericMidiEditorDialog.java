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
import javax.swing.JTextArea;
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
import java.awt.CardLayout;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Finestra di Editor MIDI generico completo:
 * - Mixer Canali (1-16): strumento GM, volume CC 7, pan CC 10, reverb CC 91, chorus CC 93, trasposizione, mute/solo
 * - Tempo (BPM) e Metadati (FF 51, FF 58, FF 59, FF 03, FF 02, FF 06)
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
    private final JCheckBox chkPreferFlats = new JCheckBox("Bemolli (b)", false);

    // Tab 2: Tempo & Metadata
    private final TempoTableModel tempoTableModel = new TempoTableModel();
    private final JTable tempoTable = new JTable(tempoTableModel);
    private final JSpinner spTargetBpm = new JSpinner(new SpinnerNumberModel(120.0, 20.0, 300.0, 1.0));
    private final MetaTableModel metaTableModel = new MetaTableModel();
    private final JTable metaTable = new JTable(metaTableModel);

    // Tab 3: Event List
    private final JComboBox<String> cmbFilterTrack = new JComboBox<String>();
    private final JComboBox<String> cmbFilterChannel = new JComboBox<String>();
    private final JComboBox<String> cmbFilterKind = new JComboBox<String>(new String[]{
            "Tutti i tipi", "Note", "Control Change (CC)", "Program Change",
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

        // Center: 3 tabs
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Mixer Canali (1-16)", buildMixerTab());
        tabs.addTab("Tempo (BPM) & Metadati", buildTempoMetaTab());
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

        JPanel bar1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        chkOnlyActiveChannels.addActionListener(e -> mixerTableModel.reload());
        bar1.add(chkOnlyActiveChannels);

        JButton btnResetMute = new JButton("Reset Mute/Solo");
        btnResetMute.addActionListener(e -> {
            for (int i = 0; i < 16; i++) {
                channelMuted[i] = false;
                channelSolo[i] = false;
            }
            mixerTableModel.fireTableDataChanged();
            restartPlaybackIfPlaying();
        });
        bar1.add(btnResetMute);

        JButton btnRemoveMuted = new JButton("Elimina canali mutati dal MIDI");
        btnRemoveMuted.setToolTipText("Rimuove permanentemente gli eventi dei canali in Mute (o non in Solo) dal MIDI");
        btnRemoveMuted.addActionListener(e -> removeMutedChannelsAction());
        bar1.add(btnRemoveMuted);

        JPanel bar2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        bar2.add(new JLabel("Trasponi brano (±):"));
        spGlobalTranspose.setPreferredSize(new Dimension(58, 24));
        bar2.add(spGlobalTranspose);
        bar2.add(chkTransposeChordsToo);
        bar2.add(chkPreferFlats);
        chkTransposeChordsToo.addActionListener(e -> chkPreferFlats.setEnabled(chkTransposeChordsToo.isSelected()));
        JButton btnDoTranspose = new JButton("Trasponi");
        btnDoTranspose.addActionListener(e -> transposeWholeSong());
        bar2.add(btnDoTranspose);

        JPanel north = new JPanel(new BorderLayout(0, 2));
        north.add(bar1, BorderLayout.NORTH);
        north.add(bar2, BorderLayout.SOUTH);
        p.add(north, BorderLayout.NORTH);

        mixerTable.setRowHeight(24);
        mixerTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        // Combo editor for MIDI channel (1-16)
        Integer[] chChoices = new Integer[16];
        for (int i = 0; i < 16; i++) {
            chChoices[i] = i + 1;
        }
        JComboBox<Integer> chCombo = new JComboBox<Integer>(chChoices);
        TableColumn chCol = mixerTable.getColumnModel().getColumn(0);
        chCol.setCellEditor(new DefaultCellEditor(chCombo));
        chCol.setPreferredWidth(58);
        // Combo editor for GM instruments
        String[] gmChoices = new String[128];
        for (int i = 0; i < 128; i++) {
            gmChoices[i] = String.format("%03d - %s", i, MidiEditorModel.GM_INSTRUMENTS[i]);
        }
        JComboBox<String> gmCombo = new JComboBox<String>(gmChoices);
        TableColumn progCol = mixerTable.getColumnModel().getColumn(3);
        progCol.setCellEditor(new DefaultCellEditor(gmCombo));
        progCol.setPreferredWidth(230);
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
        JLabel hint = new JLabel("Modifica Canale MIDI (Ch 1-16), Strumento GM, Volume (0-127), Pan (0=L, 64=C, 127=R), Reverb, Chorus o Trasponi (± semitoni) direttamente in tabella.");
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

    // ==================== Tab 3: Full Event List ====================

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
        eventTable.getColumnModel().getColumn(0).setPreferredWidth(46);
        eventTable.getColumnModel().getColumn(1).setPreferredWidth(46);
        eventTable.getColumnModel().getColumn(2).setPreferredWidth(66);
        eventTable.getColumnModel().getColumn(3).setPreferredWidth(74);
        eventTable.getColumnModel().getColumn(4).setPreferredWidth(72);
        eventTable.getColumnModel().getColumn(5).setPreferredWidth(80);
        eventTable.getColumnModel().getColumn(6).setPreferredWidth(46);
        eventTable.getColumnModel().getColumn(7).setPreferredWidth(170);
        eventTable.getColumnModel().getColumn(8).setPreferredWidth(300);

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
            if (src.getKind() == MidiEditorModel.EventKind.NOTE_ON) {
                MidiEditorModel.MidiEventItem pairedOff = eventTableModel.getPairedNoteOff(src);
                if (pairedOff != null) {
                    MidiEditorModel.MidiEventItem offCopy = pairedOff.copy(model.allocateEventId());
                    offCopy.orderHint = model.allocateOrderHint();
                    model.addEvent(offCopy);
                }
            }
        }
        markDirty("Duplicati " + rows.length + " eventi.");
        refreshAllViews();
    }

    private void deleteSelectedEvents() {
        int[] rows = eventTable.getSelectedRows();
        if (rows == null || rows.length == 0) {
            return;
        }
        List<MidiEditorModel.MidiEventItem> toRemove = new ArrayList<MidiEditorModel.MidiEventItem>(rows.length * 2);
        for (int i = 0; i < rows.length; i++) {
            MidiEditorModel.MidiEventItem ev = eventTableModel.getItem(rows[i]);
            toRemove.add(ev);
            if (ev.getKind() == MidiEditorModel.EventKind.NOTE_ON) {
                MidiEditorModel.MidiEventItem pairedOff = eventTableModel.getPairedNoteOff(ev);
                if (pairedOff != null) {
                    toRemove.add(pairedOff);
                }
            }
        }
        for (int i = 0; i < toRemove.size(); i++) {
            model.removeEvent(toRemove.get(i));
        }
        markDirty("Eliminati " + rows.length + " eventi MIDI.");
        refreshAllViews();
        restartPlaybackIfPlaying();
    }

    private static String[] buildNoteNameChoices() {
        String[] names = new String[128];
        for (int i = 0; i < 128; i++) {
            names[i] = MidiEditorModel.formatNoteName(i);
        }
        return names;
    }

    private static String[] buildCcChoices() {
        String[] items = new String[128];
        for (int i = 0; i < 128; i++) {
            String name = MidiEditorModel.ccName(i);
            items[i] = name.startsWith("CC #") ? name : ("CC " + i + " - " + name);
        }
        return items;
    }

    private static String[] buildProgramChoices(boolean drumChannel) {
        String[] items = new String[128];
        for (int i = 0; i < 128; i++) {
            if (drumChannel) {
                items[i] = i + " - Drum Kit #" + i;
            } else {
                String gm = (i < MidiEditorModel.GM_INSTRUMENTS.length) ? MidiEditorModel.GM_INSTRUMENTS[i] : ("Program " + i);
                items[i] = i + " - " + gm;
            }
        }
        return items;
    }

    private static void syncSliderAndSpinner(JSlider slider, JSpinner spinner) {
        final boolean[] syncing = {false};
        slider.addChangeListener(e -> {
            if (syncing[0]) return;
            syncing[0] = true;
            try {
                spinner.setValue(Integer.valueOf(slider.getValue()));
            } finally {
                syncing[0] = false;
            }
        });
        spinner.addChangeListener(e -> {
            if (syncing[0]) return;
            syncing[0] = true;
            try {
                slider.setValue(((Number) spinner.getValue()).intValue());
            } finally {
                syncing[0] = false;
            }
        });
    }

    private static String formatHexPreview(String hexText) {
        try {
            byte[] bytes = MidiEditorModel.parseHexBytes(hexText);
            StringBuilder ascii = new StringBuilder();
            int lim = Math.min(bytes.length, 40);
            for (int i = 0; i < lim; i++) {
                int b = bytes[i] & 0xFF;
                ascii.append((b >= 32 && b <= 126) ? (char) b : '.');
            }
            if (bytes.length > lim) {
                ascii.append("...");
            }
            return bytes.length + " byte | ASCII: " + ascii.toString();
        } catch (Exception ex) {
            return "Hex non valido: " + ex.getMessage();
        }
    }

    private void openEventEditorDialog(MidiEditorModel.MidiEventItem existing, int preferredStatus) {
        String[] typeOptions = {
            "Nota (Note On + Durata)",   // 0
            "Control Change (CC)",       // 1
            "Program Change (PC)",       // 2
            "Pitch Bend",                // 3
            "Channel Aftertouch",        // 4
            "Poly Aftertouch",           // 5
            "Meta: Lyric (FF 05)",       // 6
            "Meta: Text (FF 01)",        // 7
            "Meta: Track Name (FF 03)",  // 8
            "Meta: Copyright (FF 02)",   // 9
            "Meta: Marker (FF 06)",      // 10
            "Meta: Set Tempo BPM (FF 51)", // 11
            "Meta: Generico (hex)",      // 12
            "SysEx (F0 ... F7)"          // 13
        };
        JComboBox<String> cmbType = new JComboBox<String>(typeOptions);
        JSpinner spTrack = new JSpinner(new SpinnerNumberModel(
                existing != null ? existing.trackIndex : 0, 0, Math.max(0, model.getTrackCount() - 1), 1));
        JSpinner spTick = new JSpinner(new SpinnerNumberModel(
                existing != null ? (long) existing.tick : getCurrentPlayheadTick(), 0L, MidiEditorModel.MAX_TICK, 120L));
        JSpinner spCh = new JSpinner(new SpinnerNumberModel(
                existing != null && existing.isChannelEvent() ? existing.getChannel() + 1 : 1, 1, 16, 1));

        MidiEditorModel.MidiEventItem existingPairedOff =
                (existing != null && existing.getKind() == MidiEditorModel.EventKind.NOTE_ON)
                        ? eventTableModel.getPairedNoteOff(existing) : null;
        int ppq = Math.max(1, model.getDivision());
        long initDur = (existingPairedOff != null)
                ? Math.max(0L, existingPairedOff.tick - existing.tick)
                : (long) ppq;

        // --- Card 0: Note editor (note names C-1..G9, velocity slider+spinner, duration in ticks + presets) ---
        JComboBox<String> cmbNote = new JComboBox<String>(buildNoteNameChoices());
        cmbNote.setSelectedIndex(existing != null && existing.isChannelEvent() ? MidiEditorModel.clamp7(existing.data1) : 60);
        int initVel = (existing != null && existing.getKind() == MidiEditorModel.EventKind.NOTE_ON)
                ? Math.max(1, MidiEditorModel.clamp7(existing.data2)) : 100;
        JSlider slNoteVel = new JSlider(1, 127, initVel);
        JSpinner spNoteVel = new JSpinner(new SpinnerNumberModel(initVel, 1, 127, 1));
        syncSliderAndSpinner(slNoteVel, spNoteVel);
        JSpinner spNoteDur = new JSpinner(new SpinnerNumberModel(initDur, 0L, MidiEditorModel.MAX_TICK, (long) Math.max(1, ppq / 4)));

        JPanel noteCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; noteCard.add(new JLabel("Nota:"), cg);
            cg.gridx = 1; cg.weightx = 1.0; noteCard.add(cmbNote, cg);
            cg.gridx = 0; cg.gridy = 1; cg.weightx = 0.0; noteCard.add(new JLabel("Velocity (1-127):"), cg);
            JPanel velRow = new JPanel(new BorderLayout(6, 0));
            velRow.add(slNoteVel, BorderLayout.CENTER);
            velRow.add(spNoteVel, BorderLayout.EAST);
            cg.gridx = 1; cg.weightx = 1.0; noteCard.add(velRow, cg);
            cg.gridx = 0; cg.gridy = 2; cg.weightx = 0.0; noteCard.add(new JLabel("Durata (ticks):"), cg);
            JPanel durRow = new JPanel(new BorderLayout(6, 4));
            durRow.add(spNoteDur, BorderLayout.NORTH);
            JPanel durPresets = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
            String[] dLbls = {"1/16", "1/8", "1/4", "1/2", "1/1"};
            long[] dVals = {Math.max(1L, ppq / 4L), Math.max(1L, ppq / 2L), (long) ppq, ppq * 2L, ppq * 4L};
            for (int di = 0; di < dLbls.length; di++) {
                final long dv = dVals[di];
                JButton b = new JButton(dLbls[di]);
                b.setMargin(new Insets(1, 6, 1, 6));
                b.addActionListener(e -> spNoteDur.setValue(Long.valueOf(dv)));
                durPresets.add(b);
            }
            durRow.add(durPresets, BorderLayout.SOUTH);
            cg.gridx = 1; cg.weightx = 1.0; noteCard.add(durRow, cg);
        }

        // --- Card 1: Control Change (named CC combo + value slider/spinner) ---
        JComboBox<String> cmbCc = new JComboBox<String>(buildCcChoices());
        cmbCc.setSelectedIndex(existing != null && (existing.status & 0xF0) == 0xB0 ? MidiEditorModel.clamp7(existing.data1) : 7);
        int initCcVal = (existing != null && (existing.status & 0xF0) == 0xB0) ? MidiEditorModel.clamp7(existing.data2) : 100;
        JSlider slCcVal = new JSlider(0, 127, initCcVal);
        JSpinner spCcVal = new JSpinner(new SpinnerNumberModel(initCcVal, 0, 127, 1));
        syncSliderAndSpinner(slCcVal, spCcVal);
        JPanel ccCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; ccCard.add(new JLabel("Controller (CC):"), cg);
            cg.gridx = 1; cg.weightx = 1.0; ccCard.add(cmbCc, cg);
            cg.gridx = 0; cg.gridy = 1; cg.weightx = 0.0; ccCard.add(new JLabel("Valore (0-127):"), cg);
            JPanel valRow = new JPanel(new BorderLayout(6, 0));
            valRow.add(slCcVal, BorderLayout.CENTER);
            valRow.add(spCcVal, BorderLayout.EAST);
            cg.gridx = 1; cg.weightx = 1.0; ccCard.add(valRow, cg);
        }

        // --- Card 2: Program Change (GM Instrument / Drum Kit combo) ---
        boolean initDrum = (existing != null && existing.isChannelEvent() && existing.getChannel() == 9);
        JComboBox<String> cmbPc = new JComboBox<String>(buildProgramChoices(initDrum));
        cmbPc.setSelectedIndex(existing != null && (existing.status & 0xF0) == 0xC0 ? MidiEditorModel.clamp7(existing.data1) : 0);
        spCh.addChangeListener(e -> {
            boolean drum = (((Number) spCh.getValue()).intValue() == 10);
            int sel = Math.max(0, cmbPc.getSelectedIndex());
            String[] items = buildProgramChoices(drum);
            cmbPc.removeAllItems();
            for (int i = 0; i < items.length; i++) {
                cmbPc.addItem(items[i]);
            }
            cmbPc.setSelectedIndex(sel);
        });
        JPanel pcCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; pcCard.add(new JLabel("Strumento / Program:"), cg);
            cg.gridx = 1; cg.weightx = 1.0; pcCard.add(cmbPc, cg);
        }

        // --- Card 3: Pitch Bend (-8192..+8191) ---
        int initBend = 0;
        if (existing != null && (existing.status & 0xF0) == 0xE0) {
            initBend = (((existing.data2 & 0x7F) << 7) | (existing.data1 & 0x7F)) - 8192;
        }
        JSlider slBend = new JSlider(-8192, 8191, initBend);
        JSpinner spBend = new JSpinner(new SpinnerNumberModel(initBend, -8192, 8191, 64));
        syncSliderAndSpinner(slBend, spBend);
        JButton btnBendCenter = new JButton("Centro (0)");
        btnBendCenter.addActionListener(e -> spBend.setValue(Integer.valueOf(0)));
        JPanel bendCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; bendCard.add(new JLabel("Pitch Bend:"), cg);
            JPanel bRow = new JPanel(new BorderLayout(6, 0));
            bRow.add(slBend, BorderLayout.CENTER);
            bRow.add(spBend, BorderLayout.EAST);
            cg.gridx = 1; cg.weightx = 1.0; bendCard.add(bRow, cg);
            cg.gridx = 1; cg.gridy = 1; cg.fill = GridBagConstraints.NONE; bendCard.add(btnBendCenter, cg);
        }

        // --- Card 4: Channel Aftertouch ---
        int initChAt = (existing != null && (existing.status & 0xF0) == 0xD0) ? MidiEditorModel.clamp7(existing.data1) : 64;
        JSlider slChAt = new JSlider(0, 127, initChAt);
        JSpinner spChAt = new JSpinner(new SpinnerNumberModel(initChAt, 0, 127, 1));
        syncSliderAndSpinner(slChAt, spChAt);
        JPanel chAtCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; chAtCard.add(new JLabel("Pressione (0-127):"), cg);
            JPanel aRow = new JPanel(new BorderLayout(6, 0));
            aRow.add(slChAt, BorderLayout.CENTER);
            aRow.add(spChAt, BorderLayout.EAST);
            cg.gridx = 1; cg.weightx = 1.0; chAtCard.add(aRow, cg);
        }

        // --- Card 5: Poly Aftertouch (Note name + Pressure) ---
        JComboBox<String> cmbPolyNote = new JComboBox<String>(buildNoteNameChoices());
        cmbPolyNote.setSelectedIndex(existing != null && (existing.status & 0xF0) == 0xA0 ? MidiEditorModel.clamp7(existing.data1) : 60);
        int initPolyPr = (existing != null && (existing.status & 0xF0) == 0xA0) ? MidiEditorModel.clamp7(existing.data2) : 64;
        JSlider slPolyPr = new JSlider(0, 127, initPolyPr);
        JSpinner spPolyPr = new JSpinner(new SpinnerNumberModel(initPolyPr, 0, 127, 1));
        syncSliderAndSpinner(slPolyPr, spPolyPr);
        JPanel polyAtCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; polyAtCard.add(new JLabel("Nota:"), cg);
            cg.gridx = 1; cg.weightx = 1.0; polyAtCard.add(cmbPolyNote, cg);
            cg.gridx = 0; cg.gridy = 1; cg.weightx = 0.0; polyAtCard.add(new JLabel("Pressione (0-127):"), cg);
            JPanel pRow = new JPanel(new BorderLayout(6, 0));
            pRow.add(slPolyPr, BorderLayout.CENTER);
            pRow.add(spPolyPr, BorderLayout.EAST);
            cg.gridx = 1; cg.weightx = 1.0; polyAtCard.add(pRow, cg);
        }

        // --- Card 6: Text Meta (Lyric / Text / Track Name / Copyright / Marker) ---
        JTextField txtMetaText = new JTextField(28);
        String initialTextPayloadDisplay = null;
        JPanel textMetaCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; textMetaCard.add(new JLabel("Testo:"), cg);
            cg.gridx = 1; cg.weightx = 1.0; textMetaCard.add(txtMetaText, cg);
        }

        // --- Card 7: Tempo BPM ---
        double initBpm = (existing != null && existing.status == 0xFF && existing.metaType == 0x51)
                ? existing.getTempoBpm() : 120.0;
        JSpinner spMetaBpm = new JSpinner(new SpinnerNumberModel(
                Math.max(20.0, Math.min(300.0, initBpm)), 20.0, 300.0, 0.5));
        JPanel tempoCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; tempoCard.add(new JLabel("Tempo (BPM):"), cg);
            cg.gridx = 1; cg.weightx = 1.0; tempoCard.add(spMetaBpm, cg);
        }

        // --- Card 8: Generic Meta (Meta type + multi-line Hex) ---
        JSpinner spMetaType = new JSpinner(new SpinnerNumberModel(
                existing != null && existing.status == 0xFF ? existing.metaType : 0x01, 0, 127, 1));
        JTextArea txtMetaHex = new JTextArea(4, 38);
        txtMetaHex.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        txtMetaHex.setLineWrap(true);
        txtMetaHex.setWrapStyleWord(true);
        JPanel genericMetaCard = new JPanel(new GridBagLayout());
        {
            GridBagConstraints cg = new GridBagConstraints();
            cg.insets = new Insets(4, 4, 4, 4);
            cg.anchor = GridBagConstraints.WEST;
            cg.fill = GridBagConstraints.HORIZONTAL;
            cg.gridx = 0; cg.gridy = 0; genericMetaCard.add(new JLabel("Meta Type (0-127):"), cg);
            cg.gridx = 1; cg.weightx = 1.0; genericMetaCard.add(spMetaType, cg);
            cg.gridx = 0; cg.gridy = 1; cg.weightx = 0.0; cg.anchor = GridBagConstraints.NORTHWEST;
            genericMetaCard.add(new JLabel("Dati Hex:"), cg);
            cg.gridx = 1; cg.weightx = 1.0; cg.fill = GridBagConstraints.BOTH;
            genericMetaCard.add(new JScrollPane(txtMetaHex), cg);
        }

        // --- Card 9: SysEx (Multi-line Hex editor + live byte count & ASCII preview) ---
        JTextArea txtSysExHex = new JTextArea(5, 40);
        txtSysExHex.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        txtSysExHex.setLineWrap(true);
        txtSysExHex.setWrapStyleWord(true);
        JLabel lblSysExPreview = new JLabel("0 byte");
        lblSysExPreview.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        lblSysExPreview.setForeground(new Color(70, 90, 120));
        txtSysExHex.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { lblSysExPreview.setText(formatHexPreview(txtSysExHex.getText())); }
            @Override public void removeUpdate(DocumentEvent e) { lblSysExPreview.setText(formatHexPreview(txtSysExHex.getText())); }
            @Override public void changedUpdate(DocumentEvent e) { lblSysExPreview.setText(formatHexPreview(txtSysExHex.getText())); }
        });
        JPanel sysExCard = new JPanel(new BorderLayout(4, 4));
        sysExCard.add(new JLabel("Dati SysEx Hex (es. 00 20 24 00 ... F7):"), BorderLayout.NORTH);
        sysExCard.add(new JScrollPane(txtSysExHex), BorderLayout.CENTER);
        sysExCard.add(lblSysExPreview, BorderLayout.SOUTH);

        if (existing != null) {
            if (existing.status == 0xFF) {
                switch (existing.metaType) {
                    case 0x05:
                        cmbType.setSelectedIndex(6);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtMetaText.setText(initialTextPayloadDisplay);
                        break;
                    case 0x01:
                        cmbType.setSelectedIndex(7);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtMetaText.setText(initialTextPayloadDisplay);
                        break;
                    case 0x03:
                        cmbType.setSelectedIndex(8);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtMetaText.setText(initialTextPayloadDisplay);
                        break;
                    case 0x02:
                        cmbType.setSelectedIndex(9);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtMetaText.setText(initialTextPayloadDisplay);
                        break;
                    case 0x06:
                        cmbType.setSelectedIndex(10);
                        initialTextPayloadDisplay = escapeCrLfForField(existing.payload);
                        txtMetaText.setText(initialTextPayloadDisplay);
                        break;
                    case 0x51:
                        cmbType.setSelectedIndex(11);
                        break;
                    default:
                        cmbType.setSelectedIndex(12);
                        txtMetaHex.setText(MidiEditorModel.bytesToHex(existing.payload, 0));
                        break;
                }
            } else if (existing.status == 0xF0 || existing.status == 0xF7) {
                cmbType.setSelectedIndex(13);
                txtSysExHex.setText(MidiEditorModel.bytesToHex(existing.payload, 0));
                lblSysExPreview.setText(formatHexPreview(txtSysExHex.getText()));
            } else {
                int hi = existing.status & 0xF0;
                if (hi == 0x90 || hi == 0x80) cmbType.setSelectedIndex(0);
                else if (hi == 0xB0) cmbType.setSelectedIndex(1);
                else if (hi == 0xC0) cmbType.setSelectedIndex(2);
                else if (hi == 0xE0) cmbType.setSelectedIndex(3);
                else if (hi == 0xD0) cmbType.setSelectedIndex(4);
                else if (hi == 0xA0) cmbType.setSelectedIndex(5);
            }
        } else if (preferredStatus == 0xFF) {
            cmbType.setSelectedIndex(8); // Track Name
        }

        CardLayout cardLayout = new CardLayout();
        JPanel cardPanel = new JPanel(cardLayout);
        cardPanel.setBorder(BorderFactory.createTitledBorder("Dettagli evento"));
        cardPanel.add(noteCard, "NOTE");
        cardPanel.add(ccCard, "CC");
        cardPanel.add(pcCard, "PC");
        cardPanel.add(bendCard, "BEND");
        cardPanel.add(chAtCard, "CH_AT");
        cardPanel.add(polyAtCard, "POLY_AT");
        cardPanel.add(textMetaCard, "TEXT");
        cardPanel.add(tempoCard, "TEMPO");
        cardPanel.add(genericMetaCard, "META_HEX");
        cardPanel.add(sysExCard, "SYSEX");

        JLabel lblCh = new JLabel("Canale (1-16):");
        Runnable updateCard = () -> {
            int idx = cmbType.getSelectedIndex();
            boolean isChan = idx <= 5;
            lblCh.setVisible(isChan);
            spCh.setVisible(isChan);
            if (idx == 0) cardLayout.show(cardPanel, "NOTE");
            else if (idx == 1) cardLayout.show(cardPanel, "CC");
            else if (idx == 2) cardLayout.show(cardPanel, "PC");
            else if (idx == 3) cardLayout.show(cardPanel, "BEND");
            else if (idx == 4) cardLayout.show(cardPanel, "CH_AT");
            else if (idx == 5) cardLayout.show(cardPanel, "POLY_AT");
            else if (idx <= 10) cardLayout.show(cardPanel, "TEXT");
            else if (idx == 11) cardLayout.show(cardPanel, "TEMPO");
            else if (idx == 12) cardLayout.show(cardPanel, "META_HEX");
            else cardLayout.show(cardPanel, "SYSEX");
        };
        cmbType.addActionListener(e -> updateCard.run());
        updateCard.run();

        JPanel header = new JPanel(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.insets = new Insets(4, 4, 4, 4);
        g.anchor = GridBagConstraints.WEST;
        g.fill = GridBagConstraints.HORIZONTAL;

        int row = 0;
        g.gridx = 0; g.gridy = row; header.add(new JLabel("Tipo evento:"), g);
        g.gridx = 1; g.weightx = 1.0; header.add(cmbType, g); row++;
        g.gridx = 0; g.gridy = row; g.weightx = 0.0; header.add(new JLabel("Traccia:"), g);
        g.gridx = 1; g.weightx = 1.0; header.add(spTrack, g); row++;
        g.gridx = 0; g.gridy = row; g.weightx = 0.0; header.add(new JLabel("Tick:"), g);
        g.gridx = 1; g.weightx = 1.0; header.add(spTick, g); row++;
        g.gridx = 0; g.gridy = row; g.weightx = 0.0; header.add(lblCh, g);
        g.gridx = 1; g.weightx = 1.0; header.add(spCh, g);

        JPanel form = new JPanel(new BorderLayout(6, 8));
        form.add(header, BorderLayout.NORTH);
        form.add(cardPanel, BorderLayout.CENTER);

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

            if (idx == 0) {
                int pitch = MidiEditorModel.clamp7(cmbNote.getSelectedIndex());
                int vel = Math.max(1, MidiEditorModel.clamp7(((Number) spNoteVel.getValue()).intValue()));
                long dur = Math.max(0L, ((Number) spNoteDur.getValue()).longValue());
                if (existing == null) {
                    model.addNoteWithDuration(trk, tk, ch, pitch, vel, dur);
                    markDirty("Aggiunta nota " + MidiEditorModel.formatNoteName(pitch) + " (" + dur + " tick).");
                } else {
                    model.updateNoteWithDuration(existing, existingPairedOff, trk, tk, ch, pitch, vel, dur);
                    markDirty("Aggiornata nota " + MidiEditorModel.formatNoteName(pitch) + " (" + dur + " tick).");
                }
                refreshAllViews();
                restartPlaybackIfPlaying();
                return;
            }

            MidiEditorModel.MidiEventItem staged = new MidiEditorModel.MidiEventItem();
            staged.tick = tk;
            if (idx == 1) {
                staged.status = 0xB0 | ch;
                staged.data1 = MidiEditorModel.clamp7(cmbCc.getSelectedIndex());
                staged.data2 = MidiEditorModel.clamp7(((Number) spCcVal.getValue()).intValue());
            } else if (idx == 2) {
                staged.status = 0xC0 | ch;
                staged.data1 = MidiEditorModel.clamp7(cmbPc.getSelectedIndex());
                staged.data2 = 0;
            } else if (idx == 3) {
                int bendVal = ((Number) spBend.getValue()).intValue() + 8192;
                bendVal = Math.max(0, Math.min(16383, bendVal));
                staged.status = 0xE0 | ch;
                staged.data1 = bendVal & 0x7F;
                staged.data2 = (bendVal >> 7) & 0x7F;
            } else if (idx == 4) {
                staged.status = 0xD0 | ch;
                staged.data1 = MidiEditorModel.clamp7(((Number) spChAt.getValue()).intValue());
                staged.data2 = 0;
            } else if (idx == 5) {
                staged.status = 0xA0 | ch;
                staged.data1 = MidiEditorModel.clamp7(cmbPolyNote.getSelectedIndex());
                staged.data2 = MidiEditorModel.clamp7(((Number) spPolyPr.getValue()).intValue());
            } else if (idx <= 10) {
                int[] metaTypes = {0x05, 0x01, 0x03, 0x02, 0x06};
                staged.status = 0xFF;
                staged.metaType = metaTypes[idx - 6];
                if (existing != null && existing.status == 0xFF && existing.payload != null
                        && initialTextPayloadDisplay != null
                        && initialTextPayloadDisplay.equals(txtMetaText.getText())) {
                    staged.payload = Arrays.copyOf(existing.payload, existing.payload.length);
                } else {
                    staged.payload = unescapeCrLfFromField(txtMetaText.getText()).getBytes(MidiEditorModel.MIDI_CHARSET);
                }
            } else if (idx == 11) {
                double bpm = ((Number) spMetaBpm.getValue()).doubleValue();
                if (Double.isNaN(bpm) || Double.isInfinite(bpm) || bpm <= 0.0) {
                    throw new IllegalArgumentException("BPM deve essere un numero positivo.");
                }
                staged.setTempoBpm(bpm);
            } else if (idx == 12) {
                int mt = ((Number) spMetaType.getValue()).intValue() & 0x7F;
                if (mt == 0x2F) {
                    throw new IllegalArgumentException("End of Track (0x2F) viene gestito automaticamente.");
                }
                staged.status = 0xFF;
                staged.metaType = mt;
                staged.payload = MidiEditorModel.parseHexBytes(txtMetaHex.getText());
            } else {
                byte[] pay = MidiEditorModel.parseHexBytes(txtSysExHex.getText());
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
                if (existingPairedOff != null) {
                    model.removeEvent(existingPairedOff);
                }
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
            if (c == 0) return cs.active;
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
            if (c == 0) {
                if (val == null || !cs.active) return;
                int targetOneBased;
                try {
                    targetOneBased = Integer.parseInt(val.toString().trim());
                } catch (NumberFormatException ignored) {
                    return;
                }
                int targetCh = Math.max(1, Math.min(16, targetOneBased)) - 1;
                if (targetCh == ch) {
                    return;
                }
                List<MidiEditorModel.ChannelSummary> all = model.analyzeChannels();
                boolean targetActive = all.get(targetCh).active;
                boolean swap = false;
                if (targetActive) {
                    Object[] options = {
                        "Scambia Ch " + (ch + 1) + " \u2194 Ch " + (targetCh + 1),
                        "Unisci in Ch " + (targetCh + 1),
                        "Annulla"
                    };
                    int choice = JOptionPane.showOptionDialog(
                            GenericMidiEditorDialog.this,
                            "Il canale MIDI " + (targetCh + 1) + " contiene gi\u00e0 eventi ("
                                    + all.get(targetCh).noteCount + " note).\nCome vuoi procedere?",
                            "Cambia canale MIDI",
                            JOptionPane.YES_NO_CANCEL_OPTION,
                            JOptionPane.QUESTION_MESSAGE,
                            null,
                            options,
                            options[0]);
                    if (choice == 0) {
                        swap = true;
                    } else if (choice == 1) {
                        swap = false;
                    } else {
                        return;
                    }
                }
                int updated = model.remapChannel(ch, targetCh, swap);
                if (updated > 0) {
                    if (swap) {
                        boolean tmpM = channelMuted[ch];
                        channelMuted[ch] = channelMuted[targetCh];
                        channelMuted[targetCh] = tmpM;
                        boolean tmpS = channelSolo[ch];
                        channelSolo[ch] = channelSolo[targetCh];
                        channelSolo[targetCh] = tmpS;
                        markDirty("Canali " + (ch + 1) + " e " + (targetCh + 1) + " scambiati (" + updated + " eventi).");
                    } else {
                        if (!targetActive) {
                            channelMuted[targetCh] = channelMuted[ch];
                            channelSolo[targetCh] = channelSolo[ch];
                        }
                        channelMuted[ch] = false;
                        channelSolo[ch] = false;
                        markDirty("Canale " + (ch + 1) + " spostato su canale " + (targetCh + 1) + " (" + updated + " eventi).");
                    }
                    refreshAllViews();
                    restartPlaybackIfPlaying();
                }
                return;
            }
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

    private final class EventListTableModel extends AbstractTableModel {
        private final String[] COLS = {"#", "Trk", "Tick", "Misura", "Durata", "Tipo", "Ch", "Dati", "Dettaglio"};
        private List<MidiEditorModel.MidiEventItem> rows = new ArrayList<MidiEditorModel.MidiEventItem>();
        private Map<Long, MidiEditorModel.MidiEventItem> noteOffMap = new HashMap<Long, MidiEditorModel.MidiEventItem>();

        void reload() {
            List<MidiEditorModel.MidiEventItem> all = model.getAllEvents();
            noteOffMap = model.buildNoteOffMap();
            rows = new ArrayList<MidiEditorModel.MidiEventItem>();
            int trkFilter = cmbFilterTrack.getSelectedIndex() - 1; // -1 = all
            int chSel = cmbFilterChannel.getSelectedIndex();       // 0=all, 1=meta/sysex, 2..17=ch0..15
            int kindSel = cmbFilterKind.getSelectedIndex();
            String q = txtEventSearch.getText().trim().toLowerCase(Locale.ROOT);
            int totalVisibleKind = 0;

            for (int i = 0; i < all.size(); i++) {
                MidiEditorModel.MidiEventItem ev = all.get(i);
                MidiEditorModel.EventKind k = ev.getKind();
                if (k == MidiEditorModel.EventKind.NOTE_OFF) {
                    continue;
                }
                totalVisibleKind++;
                if (trkFilter >= 0 && ev.trackIndex != trkFilter) {
                    continue;
                }
                if (chSel == 1 && ev.isChannelEvent()) {
                    continue;
                } else if (chSel >= 2 && (!ev.isChannelEvent() || ev.getChannel() != (chSel - 2))) {
                    continue;
                }
                if (kindSel == 1 && k != MidiEditorModel.EventKind.NOTE_ON) continue;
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
            eventCountLabel.setText("Mostrati: " + rows.size() + " / " + totalVisibleKind + " eventi");
            fireTableDataChanged();
        }

        MidiEditorModel.MidiEventItem getItem(int r) { return rows.get(r); }
        MidiEditorModel.MidiEventItem getPairedNoteOff(MidiEditorModel.MidiEventItem noteOn) {
            return (noteOn != null) ? noteOffMap.get(Long.valueOf(noteOn.id)) : null;
        }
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
                case 4: {
                    if (ev.getKind() == MidiEditorModel.EventKind.NOTE_ON) {
                        long dur = MidiEditorModel.getNoteDurationTicks(ev, noteOffMap);
                        return (dur >= 0) ? String.valueOf(dur) : "-";
                    }
                    return "-";
                }
                case 5: return ev.getKind().label;
                case 6: return ev.isChannelEvent() ? String.valueOf(ev.getChannel() + 1) : "-";
                case 7: return ev.formatDataSummary();
                case 8: return ev.formatDetail();
                default: return "";
            }
        }
    }
}
