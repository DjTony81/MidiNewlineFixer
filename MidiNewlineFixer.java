import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.datatransfer.DataFlavor;
import java.awt.dnd.DnDConstants;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetAdapter;
import java.awt.dnd.DropTargetDropEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.prefs.Preferences;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.UIManager;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;

/**
 * MidiNewlineFixer - GUI Swing e ingresso CLI per rimuovere i doppi a capo
 * (0D 0A / 0A 0D) dai meta-eventi Lyric (FF 05) e Text (FF 01) nei file MIDI/KAR/RMI.
 */
public class MidiNewlineFixer extends JFrame {

    private static final String APP_TITLE = "MidiNewlineFixer";

    private final JTextField sourceField = new JTextField();
    private final JTextField outputDirField = new JTextField();
    private final JTextField extField = new JTextField(CommandLine.DEFAULT_EXTENSIONS);

    private final JCheckBox chkLyric = new JCheckBox("Lyric (FF 05)", true);
    private final JCheckBox chkText = new JCheckBox("Text (FF 01)", true);
    private final JCheckBox chkCrossEvent = new JCheckBox("Anche tra eventi consecutivi", true);
    private final JCheckBox chkRecursive = new JCheckBox("Includi sottocartelle", true);
    private final JCheckBox chkAutoNewline = new JCheckBox("A capo automatici (testo senza a capo)", false);
    private final JCheckBox chkUppercase = new JCheckBox("Tutto maiuscolo", false);
    private final JCheckBox chkAccentsToApostrophe = new JCheckBox("Accenti -> apice", false);
    private final JSpinner spnMaxChars = new JSpinner(new SpinnerNumberModel(36, 10, 120, 2));
    private final JSpinner spnGapMs = new JSpinner(new SpinnerNumberModel(1200, 100, 10000, 100));
    private int lastMaxChars = 36;
    private int lastGapMs = 1200;
    private boolean revertingSpinner = false;
    private final JComboBox<String> cmbInputSource = new JComboBox<String>(new String[]{
            "Auto (WORDBOX -> Lyrics -> Text)",
            "WORDBOX / MidiSoft (SysEx)",
            "Tune1000 (FF 05)",
            "Soft Karaoke (.kar / FF 01)",
            "Solton / Ketron (FF 05 <)",
            "Generalmusic WX (FF 05)",
            "Yamaha XF (FF 05)",
            "Lyrics generico (FF 05)",
            "Text generico (FF 01)"
    });
    private final JComboBox<String> cmbOutputFormat = new JComboBox<String>(new String[]{
            "Mantieni sorgente",
            "Tune1000 (SMF 0 / FF 05)",
            "Soft Karaoke (.kar / FF 01)",
            "Solton / Ketron (FF 05 < + CC31)",
            "Generalmusic WX (SMF 0 / FF 05)",
            "WORDBOX / MidiSoft (SysEx)",
            "Yamaha XF (SMF 0 / FF 05)",
            "Lyrics generico (FF 05)",
            "Text generico (FF 01)"
    });
    private int lastInputSourceIdx = 0;
    private int lastOutputFormatIdx = 0;
    private boolean revertingCombo = false;

    private final JButton btnBrowseFile = new JButton("File...");
    private final JButton btnBrowseDir = new JButton("Cartella...");
    private final JButton btnBrowseOut = new JButton("Sfoglia...");
    private final JButton btnClearOut = new JButton("Pulisci");

    private final JButton btnAnalyze = new JButton("Analizza");
    private final JButton btnFix = new JButton("Elabora/Salva");
    private final JButton btnStop = new JButton("Stop");
    private final JButton btnClear = new JButton("Pulisci lista");

    private final JProgressBar progressBar = new JProgressBar(0, 100);
    private final JLabel statusLabel = new JLabel("Trascina file o cartelle qui oppure seleziona un percorso.");

    private final DefaultTableModel tableModel;
    private final JTable resultsTable;
    private final List<CommandLine.FileEntry> rowEntries = new ArrayList<CommandLine.FileEntry>();
    private final TextPreviewPanel previewPanel = new TextPreviewPanel();
    private static final byte[] STAGED_ORIGINAL_SENTINEL = new byte[0];
    private final Map<Path, byte[]> stagedEdits = new HashMap<Path, byte[]>();
    private final Map<Path, Deque<byte[]>> stagedUndoHistory = new HashMap<Path, Deque<byte[]>>();

    private static final String PREF_LAST_DIR = "lastDirectory";
    private static final String PREF_LAST_SOURCE = "lastSourcePath";
    private static final String PREF_LAST_OUTPUT_DIR = "lastOutputDir";
    private static final String PREF_LAST_TEXT_DIR = "lastTextDir";

    private static Preferences prefs() {
        try {
            return Preferences.userNodeForPackage(MidiNewlineFixer.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static File getSavedTextDirectory(File fallback) {
        Preferences p = prefs();
        if (p != null) {
            String saved = p.get(PREF_LAST_TEXT_DIR, "");
            if (saved != null && !saved.isEmpty()) {
                File dir = new File(saved);
                if (dir.isDirectory()) {
                    return dir;
                }
            }
        }
        return fallback;
    }

    static void saveTextDirectory(File dir) {
        if (dir == null) {
            return;
        }
        File d = dir.isDirectory() ? dir : dir.getParentFile();
        if (d == null) {
            return;
        }
        Preferences p = prefs();
        if (p != null) {
            try {
                p.put(PREF_LAST_TEXT_DIR, d.getAbsolutePath());
                p.flush();
            } catch (Throwable ignored) {}
        }
    }

    private void saveLastDirectory(File dir) {
        if (dir == null) {
            return;
        }
        File d = dir.isDirectory() ? dir : dir.getParentFile();
        if (d == null) {
            return;
        }
        lastDirectory = d;
        Preferences p = prefs();
        if (p != null) {
            try {
                p.put(PREF_LAST_DIR, d.getAbsolutePath());
                p.flush();
            } catch (Throwable ignored) {}
        }
    }

    private void saveLastSourcePath(String path) {
        Preferences p = prefs();
        if (p != null) {
            try {
                if (path == null || path.trim().isEmpty()) {
                    p.remove(PREF_LAST_SOURCE);
                } else {
                    p.put(PREF_LAST_SOURCE, path.trim());
                }
                p.flush();
            } catch (Throwable ignored) {}
        }
    }

    private void saveLastOutputDir(String path) {
        Preferences p = prefs();
        if (p != null) {
            try {
                if (path == null || path.trim().isEmpty()) {
                    p.remove(PREF_LAST_OUTPUT_DIR);
                } else {
                    p.put(PREF_LAST_OUTPUT_DIR, path.trim());
                }
                p.flush();
            } catch (Throwable ignored) {}
        }
    }

    private void restoreSavedPaths() {
        Preferences p = prefs();
        if (p == null) {
            return;
        }
        String savedDir = p.get(PREF_LAST_DIR, "");
        if (savedDir != null && !savedDir.isEmpty()) {
            File d = new File(savedDir);
            if (d.isDirectory()) {
                lastDirectory = d;
            }
        }
        String savedSrc = p.get(PREF_LAST_SOURCE, "");
        if (savedSrc != null && !savedSrc.isEmpty()) {
            File f = new File(savedSrc);
            if (f.exists()) {
                sourceField.setText(savedSrc);
                if (lastDirectory == null) {
                    lastDirectory = f.isDirectory() ? f : f.getParentFile();
                }
                if (f.isFile()) {
                    updatePreview(f.toPath());
                }
            }
        }
        String savedOut = p.get(PREF_LAST_OUTPUT_DIR, "");
        if (savedOut != null && !savedOut.isEmpty()) {
            File outDir = new File(savedOut);
            if (outDir.isDirectory()) {
                outputDirField.setText(savedOut);
            }
        }
    }

    private SwingWorker<Void, RowResult> activeWorker;
    private File lastDirectory;
    private CommandLine.FileEntry previewedEntry;
    private boolean busy = false;

    private static final class SelectedRow {
        final int modelRow;
        final CommandLine.FileEntry entry;

        SelectedRow(int modelRow, CommandLine.FileEntry entry) {
            this.modelRow = modelRow;
            this.entry = entry;
        }
    }

    private static final class RowResult {
        final int modelRow;
        final CommandLine.FileEntry entry;
        final String file;
        final String status;
        final int fixes;
        final String details;

        RowResult(int modelRow, CommandLine.FileEntry entry, String file, String status, int fixes, String details) {
            this.modelRow = modelRow;
            this.entry = entry;
            this.file = file;
            this.status = status;
            this.fixes = fixes;
            this.details = details;
        }
    }

    private static List<java.awt.Image> loadAppIcons() {
        int[] sizes = new int[]{16, 32, 48, 64, 128, 256};
        List<java.awt.Image> icons = new ArrayList<java.awt.Image>(sizes.length);
        for (int size : sizes) {
            java.net.URL url = MidiNewlineFixer.class.getResource("/assets/icon-" + size + ".png");
            if (url != null) {
                try {
                    java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(url);
                    if (img != null) {
                        icons.add(img);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return icons;
    }

    public MidiNewlineFixer() {
        super(APP_TITLE + " - Fix doppi a capo MIDI/KAR/RMI");
        List<java.awt.Image> appIcons = loadAppIcons();
        if (!appIcons.isEmpty()) {
            setIconImages(appIcons);
        }
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                if (!confirmDiscardPreviewEdits() || !confirmDiscardStagedEdits()) {
                    return;
                }
                dispose();
                System.exit(0);
            }
        });
        setMinimumSize(new Dimension(840, 640));
        setPreferredSize(new Dimension(1020, 760));

        tableModel = new DefaultTableModel(new Object[]{"File", "Stato", "Correzioni", "Dettagli"}, 0) {
            @Override
            public boolean isCellEditable(int row, int col) {
                return false;
            }

            @Override
            public Class<?> getColumnClass(int col) {
                return col == 2 ? Integer.class : String.class;
            }
        };
        resultsTable = new JTable(tableModel);
        resultsTable.setFillsViewportHeight(true);
        resultsTable.setAutoCreateRowSorter(true);
        resultsTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        resultsTable.setRowHeight(22);
        resultsTable.getColumnModel().getColumn(0).setPreferredWidth(380);
        resultsTable.getColumnModel().getColumn(1).setPreferredWidth(115);
        resultsTable.getColumnModel().getColumn(2).setPreferredWidth(80);
        resultsTable.getColumnModel().getColumn(3).setPreferredWidth(260);
        resultsTable.getColumnModel().getColumn(1).setCellRenderer(new StatusCellRenderer());

        buildUI();
        wireActions();
        installDropTarget(getContentPane());
        installDropTarget(resultsTable);
        installDropTarget(sourceField);
        installDropTarget(previewPanel);

        restoreSavedPaths();

        pack();
        setLocationRelativeTo(null);
    }

    private void buildUI() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JPanel topPanel = new JPanel(new BorderLayout(8, 8));
        topPanel.add(buildPathsPanel(), BorderLayout.NORTH);
        topPanel.add(buildOptionsPanel(), BorderLayout.CENTER);
        topPanel.add(buildActionsPanel(), BorderLayout.SOUTH);

        JScrollPane tableScroll = new JScrollPane(resultsTable);
        tableScroll.setBorder(BorderFactory.createTitledBorder("Risultati"));
        tableScroll.setMinimumSize(new Dimension(400, 120));
        previewPanel.setMinimumSize(new Dimension(400, 180));

        JSplitPane centerSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tableScroll, previewPanel);
        centerSplit.setResizeWeight(0.38);
        centerSplit.setContinuousLayout(true);

        JPanel bottomPanel = new JPanel(new BorderLayout(6, 4));
        progressBar.setStringPainted(true);
        progressBar.setString("");
        bottomPanel.add(progressBar, BorderLayout.NORTH);
        bottomPanel.add(statusLabel, BorderLayout.SOUTH);

        root.add(topPanel, BorderLayout.NORTH);
        root.add(centerSplit, BorderLayout.CENTER);
        root.add(bottomPanel, BorderLayout.SOUTH);

        setContentPane(root);
    }

    private JPanel buildPathsPanel() {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(BorderFactory.createTitledBorder("Percorsi"));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 4, 4, 4);
        c.fill = GridBagConstraints.HORIZONTAL;

        sourceField.setToolTipText("File MIDI o cartella da elaborare (supporta Drag & Drop)");
        btnBrowseFile.setToolTipText("Seleziona uno o più file MIDI/KAR/RMI");
        btnBrowseDir.setToolTipText("Seleziona una cartella contenente file MIDI");

        outputDirField.setToolTipText("Lascia vuoto per sovrascrivere i file originali sul posto");
        btnBrowseOut.setToolTipText("Scegli una cartella dove salvare i file corretti senza toccare gli originali");
        btnClearOut.setToolTipText("Svuota la cartella di output (torna a sovrascrittura sul posto)");

        c.gridx = 0; c.gridy = 0; c.weightx = 0;
        p.add(new JLabel("File / Cartella:"), c);
        c.gridx = 1; c.weightx = 1;
        p.add(sourceField, c);
        c.gridx = 2; c.weightx = 0;
        p.add(btnBrowseFile, c);
        c.gridx = 3;
        p.add(btnBrowseDir, c);

        c.gridx = 0; c.gridy = 1; c.weightx = 0;
        p.add(new JLabel("Cartella output:"), c);
        c.gridx = 1; c.weightx = 1;
        p.add(outputDirField, c);
        c.gridx = 2; c.weightx = 0;
        p.add(btnBrowseOut, c);
        c.gridx = 3;
        p.add(btnClearOut, c);

        return p;
    }

    private JPanel buildOptionsPanel() {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(BorderFactory.createTitledBorder("Opzioni"));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(3, 6, 3, 6);
        c.anchor = GridBagConstraints.WEST;

        chkLyric.setToolTipText("Correggi i meta-eventi Lyric (FF 05)");
        chkText.setToolTipText("Correggi i meta-eventi Text (FF 01)");
        chkCrossEvent.setToolTipText("Unisci anche gli a capo 0D/0A divisi tra la fine di un evento e l'inizio del successivo");
        chkRecursive.setToolTipText("Scansiona anche tutte le sottocartelle");
        extField.setToolTipText("Estensioni da includere nelle cartelle, separate da virgola (* = tutti i file)");
        chkAutoNewline.setToolTipText("Inserisce automaticamente 0D quando una riga supera il limite caratteri o c'e' una pausa lunga tra due sillabe/note");
        spnMaxChars.setToolTipText("Lunghezza massima della riga in caratteri prima di andare a capo (rispettando i confini di parola)");
        spnGapMs.setToolTipText("Margine di tempo minimo in millisecondi tra due sillabe/note per inserire automaticamente un a capo");
        spnMaxChars.setEnabled(false);
        spnGapMs.setEnabled(false);

        JPanel formatRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        cmbInputSource.setToolTipText("Sorgente testo karaoke da usare in input (in Auto: WORDBOX tranne solo '?', poi Lyrics FF 05, poi Text FF 01)");
        cmbOutputFormat.setToolTipText("Formato testo da salvare nel MIDI di output (gli altri formati testo karaoke presenti vengono eliminati)");
        formatRow.add(new JLabel("Input testo:"));
        formatRow.add(cmbInputSource);
        formatRow.add(new JLabel("Output testo:"));
        formatRow.add(cmbOutputFormat);

        JPanel metaRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        metaRow.add(new JLabel("Meta-eventi:"));
        metaRow.add(chkLyric);
        metaRow.add(chkText);
        metaRow.add(chkCrossEvent);
        chkUppercase.setToolTipText("Converte in TUTTO MAIUSCOLO il testo karaoke in output (preserva accordi e metadati)");
        metaRow.add(chkUppercase);
        chkAccentsToApostrophe.setToolTipText("Converte i caratteri accentati maiuscoli e minuscoli nelle rispettive lettere con apice (es. à -> a', È -> E')");
        metaRow.add(chkAccentsToApostrophe);

        JPanel autoNlRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        autoNlRow.add(chkAutoNewline);
        autoNlRow.add(new JLabel("Max car.:"));
        autoNlRow.add(spnMaxChars);
        autoNlRow.add(new JLabel("Pausa (ms):"));
        autoNlRow.add(spnGapMs);

        JPanel fileRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        fileRow.add(chkRecursive);
        fileRow.add(new JLabel("Estensioni:"));
        extField.setColumns(20);
        fileRow.add(extField);

        c.gridx = 0; c.gridy = 0; c.weightx = 1; c.fill = GridBagConstraints.HORIZONTAL;
        p.add(formatRow, c);
        c.gridy = 1;
        p.add(metaRow, c);
        c.gridy = 2;
        p.add(autoNlRow, c);
        c.gridy = 3;
        p.add(fileRow, c);

        return p;
    }

    private JPanel buildActionsPanel() {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        btnAnalyze.setToolTipText("Analizza i file senza modificarli per vedere quanti doppi a capo sono presenti");
        btnFix.setToolTipText("Corregge i file eliminando i doppi a capo e gli a capo iniziali");
        btnStop.setToolTipText("Interrompe l'elaborazione in corso");
        btnClear.setToolTipText("Pulisce la tabella dei risultati e l'anteprima");
        btnStop.setEnabled(false);

        p.add(btnAnalyze);
        p.add(btnFix);
        p.add(btnStop);
        p.add(btnClear);
        return p;
    }

    private void wireActions() {
        btnBrowseFile.addActionListener(e -> chooseFile());
        btnBrowseDir.addActionListener(e -> chooseDirectory(sourceField, "Seleziona cartella sorgente"));
        btnBrowseOut.addActionListener(e -> chooseDirectory(outputDirField, "Seleziona cartella di output"));
        btnClearOut.addActionListener(e -> {
            outputDirField.setText("");
            saveLastOutputDir("");
        });

        btnAnalyze.addActionListener(e -> startProcessing(true));
        btnFix.addActionListener(e -> startProcessing(false));
        btnStop.addActionListener(e -> {
            if (activeWorker != null) {
                activeWorker.cancel(true);
            }
        });
        btnClear.addActionListener(e -> {
            if (!confirmDiscardPreviewEdits() || !confirmDiscardStagedEdits()) {
                return;
            }
            tableModel.setRowCount(0);
            rowEntries.clear();
            stagedEdits.clear();
            stagedUndoHistory.clear();
            previewedEntry = null;
            previewPanel.clearPreview();
            updateFixButtonLabel();
            progressBar.setValue(0);
            progressBar.setString("");
            statusLabel.setText("Lista pulita.");
        });
        resultsTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting() && !busy) {
                updateFixButtonLabel();
                previewSelectedRow();
            }
        });
        sourceField.addActionListener(e -> {
            if (!busy) {
                String txt = sourceField.getText().trim();
                if (!txt.isEmpty()) {
                    try {
                        Path p = Paths.get(txt);
                        if (java.nio.file.Files.exists(p)) {
                            saveLastDirectory(p.toFile());
                            saveLastSourcePath(txt);
                            resultsTable.clearSelection();
                            updateFixButtonLabel();
                        }
                        if (java.nio.file.Files.isRegularFile(p)) {
                            updatePreview(p);
                        }
                    } catch (java.nio.file.InvalidPathException ignored) {}
                }
            }
        });

        java.awt.event.ActionListener refreshPreviewListener = e -> {
            if (!busy && previewedEntry != null) {
                if (!confirmDiscardPreviewEdits()) {
                    if (e.getSource() instanceof JCheckBox) {
                        JCheckBox cb = (JCheckBox) e.getSource();
                        cb.setSelected(!cb.isSelected());
                    }
                    return;
                }
                updatePreview(previewedEntry, true);
            }
        };
        chkLyric.addActionListener(refreshPreviewListener);
        chkText.addActionListener(refreshPreviewListener);
        chkCrossEvent.addActionListener(refreshPreviewListener);
        cmbInputSource.addActionListener(e -> {
            if (revertingCombo) {
                return;
            }
            if (!busy && previewedEntry != null && !confirmDiscardPreviewEdits()) {
                revertingCombo = true;
                try {
                    cmbInputSource.setSelectedIndex(lastInputSourceIdx);
                } finally {
                    revertingCombo = false;
                }
                return;
            }
            lastInputSourceIdx = cmbInputSource.getSelectedIndex();
            if (!busy && previewedEntry != null) {
                updatePreview(previewedEntry, true);
            }
        });
        cmbOutputFormat.addActionListener(e -> {
            if (revertingCombo) {
                return;
            }
            if (!busy && previewedEntry != null && !confirmDiscardPreviewEdits()) {
                revertingCombo = true;
                try {
                    cmbOutputFormat.setSelectedIndex(lastOutputFormatIdx);
                } finally {
                    revertingCombo = false;
                }
                return;
            }
            lastOutputFormatIdx = cmbOutputFormat.getSelectedIndex();
            if (!busy && previewedEntry != null) {
                updatePreview(previewedEntry, true);
            }
        });
        chkUppercase.addActionListener(e -> {
            if (!busy && previewedEntry != null && !confirmDiscardPreviewEdits()) {
                chkUppercase.setSelected(!chkUppercase.isSelected());
                return;
            }
            if (!busy && previewedEntry != null) {
                updatePreview(previewedEntry, true);
            }
        });
        chkAccentsToApostrophe.addActionListener(e -> {
            if (!busy && previewedEntry != null && !confirmDiscardPreviewEdits()) {
                chkAccentsToApostrophe.setSelected(!chkAccentsToApostrophe.isSelected());
                return;
            }
            if (!busy && previewedEntry != null) {
                updatePreview(previewedEntry, true);
            }
        });
        chkAutoNewline.addActionListener(e -> {
            if (!busy && previewedEntry != null && !confirmDiscardPreviewEdits()) {
                chkAutoNewline.setSelected(!chkAutoNewline.isSelected());
                return;
            }
            boolean on = chkAutoNewline.isSelected();
            spnMaxChars.setEnabled(!busy && on);
            spnGapMs.setEnabled(!busy && on);
            if (!busy && previewedEntry != null) {
                updatePreview(previewedEntry, true);
            }
        });
        javax.swing.event.ChangeListener spinnerRefreshListener = e -> {
            if (revertingSpinner || busy) {
                return;
            }
            if (previewedEntry != null && chkAutoNewline.isSelected()) {
                if (!confirmDiscardPreviewEdits()) {
                    revertingSpinner = true;
                    try {
                        spnMaxChars.setValue(lastMaxChars);
                        spnGapMs.setValue(lastGapMs);
                    } finally {
                        revertingSpinner = false;
                    }
                    return;
                }
                lastMaxChars = ((Number) spnMaxChars.getValue()).intValue();
                lastGapMs = ((Number) spnGapMs.getValue()).intValue();
                updatePreview(previewedEntry, true);
            } else {
                lastMaxChars = ((Number) spnMaxChars.getValue()).intValue();
                lastGapMs = ((Number) spnGapMs.getValue()).intValue();
            }
        };
        spnMaxChars.addChangeListener(spinnerRefreshListener);
        spnGapMs.addChangeListener(spinnerRefreshListener);
        previewPanel.setSaveHandler(this::applyEditedPreview);
        previewPanel.setStagedUndoHandler(new TextPreviewPanel.StagedUndoHandler() {
            @Override
            public boolean canUndoStaged(Path file) {
                return hasStagedUndo(file);
            }

            @Override
            public boolean onUndoStaged(Path file) {
                return undoStagedPreview(file);
            }
        });
    }

    private void chooseFile() {
        JFileChooser fc = new JFileChooser(lastDirectory);
        fc.setFileSelectionMode(JFileChooser.FILES_ONLY);
        fc.setMultiSelectionEnabled(false);
        fc.setFileFilter(new FileNameExtensionFilter(
                "File MIDI e derivati (*.mid, *.midi, *.kar, *.rmi, *.sty)",
                "mid", "midi", "kar", "rmi", "sty", "prs", "sst"));
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File f = fc.getSelectedFile();
            saveLastDirectory(f.getParentFile());
            sourceField.setText(f.getAbsolutePath());
            saveLastSourcePath(f.getAbsolutePath());
            resultsTable.clearSelection();
            updateFixButtonLabel();
            updatePreview(f.toPath());
        }
    }

    private void chooseDirectory(JTextField targetField, String title) {
        File startDir = lastDirectory;
        String current = targetField.getText().trim();
        if (!current.isEmpty()) {
            File cf = new File(current);
            if (cf.isDirectory()) {
                startDir = cf;
            } else if (cf.getParentFile() != null && cf.getParentFile().isDirectory()) {
                startDir = cf.getParentFile();
            }
        }
        JFileChooser fc = new JFileChooser(startDir);
        fc.setDialogTitle(title);
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File d = fc.getSelectedFile();
            saveLastDirectory(d);
            targetField.setText(d.getAbsolutePath());
            if (targetField == sourceField) {
                saveLastSourcePath(d.getAbsolutePath());
                resultsTable.clearSelection();
                updateFixButtonLabel();
            } else if (targetField == outputDirField) {
                saveLastOutputDir(d.getAbsolutePath());
            }
        }
    }

    private void installDropTarget(Component comp) {
        new DropTarget(comp, DnDConstants.ACTION_COPY, new DropTargetAdapter() {
            @Override
            @SuppressWarnings("unchecked")
            public void drop(DropTargetDropEvent dtde) {
                try {
                    dtde.acceptDrop(DnDConstants.ACTION_COPY);
                    if (dtde.getTransferable().isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                        List<File> files = (List<File>) dtde.getTransferable()
                                .getTransferData(DataFlavor.javaFileListFlavor);
                        if (files != null && !files.isEmpty()) {
                            File first = files.get(0);
                            saveLastDirectory(first.isDirectory() ? first : first.getParentFile());
                            if (files.size() == 1) {
                                sourceField.setText(first.getAbsolutePath());
                                saveLastSourcePath(first.getAbsolutePath());
                                if (!busy) {
                                    resultsTable.clearSelection();
                                    updateFixButtonLabel();
                                    if (first.isFile()) {
                                        updatePreview(first.toPath());
                                    }
                                }
                            } else {
                                StringBuilder sb = new StringBuilder();
                                for (int i = 0; i < files.size(); i++) {
                                    if (i > 0) sb.append(';');
                                    sb.append(files.get(i).getAbsolutePath());
                                }
                                sourceField.setText(sb.toString());
                                if (!busy) {
                                    resultsTable.clearSelection();
                                    updateFixButtonLabel();
                                }
                            }
                            statusLabel.setText("Selezionato via Drag & Drop: " + files.size()
                                    + (files.size() == 1 ? " elemento." : " elementi."));
                        }
                    }
                } catch (Exception ignored) {}
            }
        }, true);
    }

    private void updateFixButtonLabel() {
        int selCount = resultsTable.getSelectedRowCount();
        if (selCount > 0) {
            btnFix.setText(selCount == 1
                    ? "Elabora/Salva Selezionato (1)"
                    : "Elabora/Salva Selezionati (" + selCount + ")");
            btnFix.setToolTipText("Elabora e salva su disco solo "
                    + (selCount == 1 ? "il file selezionato" : "i " + selCount + " file selezionati")
                    + " nella tabella Risultati");
        } else {
            btnFix.setText("Elabora/Salva");
            btnFix.setToolTipText("Elabora e salva i file eliminando i doppi a capo e applicando le opzioni selezionate");
        }
    }

    private List<SelectedRow> getSelectedResultRows() {
        int[] viewRows = resultsTable.getSelectedRows();
        List<SelectedRow> selected = new ArrayList<SelectedRow>(viewRows.length);
        for (int viewRow : viewRows) {
            if (viewRow >= 0 && viewRow < resultsTable.getRowCount()) {
                int modelRow = resultsTable.convertRowIndexToModel(viewRow);
                if (modelRow >= 0 && modelRow < rowEntries.size()) {
                    selected.add(new SelectedRow(modelRow, rowEntries.get(modelRow)));
                }
            }
        }
        return selected;
    }

    private void startProcessing(final boolean dryRun) {
        if (!chkLyric.isSelected() && !chkText.isSelected()
                && selectedInputSource() != MidiFixer.InputLyricSource.WORDBOX) {
            JOptionPane.showMessageDialog(this,
                    "Attiva almeno uno tra Lyric (FF 05) e Text (FF 01), oppure seleziona WORDBOX in Input testo.",
                    APP_TITLE, JOptionPane.WARNING_MESSAGE);
            return;
        }

        final List<SelectedRow> selectedOnly = (!dryRun && resultsTable.getSelectedRowCount() > 0)
                ? getSelectedResultRows()
                : null;
        final boolean fixSelectedOnly = (selectedOnly != null && !selectedOnly.isEmpty());

        final List<Path> inputs = new ArrayList<Path>();
        if (!fixSelectedOnly) {
            String srcText = sourceField.getText().trim();
            if (srcText.isEmpty()) {
                JOptionPane.showMessageDialog(this,
                        "Seleziona prima un file o una cartella sorgente.",
                        APP_TITLE, JOptionPane.WARNING_MESSAGE);
                return;
            }
            boolean addedSingle = false;
            try {
                Path singlePath = Paths.get(srcText);
                if (java.nio.file.Files.exists(singlePath)) {
                    inputs.add(singlePath);
                    addedSingle = true;
                }
            } catch (java.nio.file.InvalidPathException ignored) {}
            if (!addedSingle) {
                for (String part : srcText.split(";")) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty()) {
                        try {
                            inputs.add(Paths.get(trimmed));
                        } catch (java.nio.file.InvalidPathException ex) {
                            JOptionPane.showMessageDialog(this,
                                    "Percorso non valido: " + trimmed,
                                    APP_TITLE, JOptionPane.ERROR_MESSAGE);
                            return;
                        }
                    }
                }
            }
            if (inputs.isEmpty()) {
                return;
            }
            saveLastDirectory(inputs.get(0).toFile());
            if (addedSingle) {
                saveLastSourcePath(srcText);
            }
        }
        saveLastOutputDir(outputDirField.getText().trim());

        final String outText = outputDirField.getText().trim();
        final Path outDir = outText.isEmpty() ? null : Paths.get(outText);
        final boolean recursive = chkRecursive.isSelected();
        final Set<String> extensions = CommandLine.parseExtensions(extField.getText());

        final MidiFixer.Options options = buildCurrentOptions(dryRun);

        if (!dryRun && previewPanel.hasUnsavedEdits() && previewedEntry != null) {
            boolean previewIncluded = !fixSelectedOnly;
            if (fixSelectedOnly) {
                Path prevNorm = normalizePathKey(previewedEntry.inputFile);
                for (SelectedRow sr : selectedOnly) {
                    if (normalizePathKey(sr.entry.inputFile).equals(prevNorm)) {
                        previewIncluded = true;
                        break;
                    }
                }
            }
            if (previewIncluded) {
                if (!previewPanel.applyPendingEdits()) {
                    return;
                }
            } else if (!confirmDiscardPreviewEdits()) {
                return;
            }
        } else if (!confirmDiscardPreviewEdits()) {
            return;
        }
        if (dryRun && !confirmDiscardStagedEdits()) {
            return;
        }
        if (!fixSelectedOnly) {
            tableModel.setRowCount(0);
            rowEntries.clear();
            if (dryRun) {
                stagedEdits.clear();
                stagedUndoHistory.clear();
            }
            previewedEntry = null;
            previewPanel.clearPreview();
            updateFixButtonLabel();
        }
        final Map<Path, byte[]> stagedForRun = dryRun
                ? java.util.Collections.<Path, byte[]>emptyMap()
                : new HashMap<Path, byte[]>(stagedEdits);
        setBusy(true);
        progressBar.setIndeterminate(!fixSelectedOnly);
        progressBar.setString(fixSelectedOnly ? "Salvataggio selezionati..." : "Ricerca file...");
        statusLabel.setText(fixSelectedOnly
                ? "Salvataggio dei " + selectedOnly.size() + " file selezionati in corso..."
                : "Scansione dei file in corso...");

        activeWorker = new SwingWorker<Void, RowResult>() {
            private int totalFiles = 0;
            private int processedFiles = 0;
            private int affectedFiles = 0;
            private int totalFixes = 0;
            private int wordBoxQFiles = 0;
            private int errorFiles = 0;
            private String fatalError = null;

            @Override
            protected Void doInBackground() {
                List<SelectedRow> workItems = new ArrayList<SelectedRow>();
                if (fixSelectedOnly) {
                    workItems.addAll(selectedOnly);
                } else {
                    List<CommandLine.FileEntry> entries;
                    try {
                        entries = CommandLine.collectFiles(inputs, recursive, extensions);
                    } catch (IOException e) {
                        fatalError = e.getMessage();
                        return null;
                    }
                    for (CommandLine.FileEntry entry : entries) {
                        workItems.add(new SelectedRow(-1, entry));
                    }
                }

                totalFiles = workItems.size();
                SwingUtilities.invokeLater(() -> {
                    progressBar.setIndeterminate(false);
                    progressBar.setMaximum(Math.max(1, totalFiles));
                    progressBar.setValue(0);
                });

                java.util.Set<Path> usedOutputs = new java.util.HashSet<Path>();
                for (SelectedRow item : workItems) {
                    if (isCancelled()) {
                        break;
                    }
                    CommandLine.FileEntry entry = item.entry;
                    int modelRow = item.modelRow;
                    String displayPath = (entry.baseDir != null)
                            ? entry.baseDir.relativize(entry.inputFile).toString()
                            : entry.inputFile.getFileName().toString();
                    try {
                        Path outPath = entry.resolveOutput(outDir);
                        if (outPath != null && !usedOutputs.add(outPath.toAbsolutePath().normalize())) {
                            errorFiles++;
                            publish(new RowResult(modelRow, entry, displayPath, "Errore", 0,
                                    "Conflitto di destinazione in output: " + outPath));
                            processedFiles++;
                            final int done = processedFiles;
                            SwingUtilities.invokeLater(() -> {
                                progressBar.setValue(done);
                                progressBar.setString(done + " / " + totalFiles);
                            });
                            continue;
                        }
                        byte[] stagedBytes = (!dryRun) ? stagedForRun.get(normalizePathKey(entry.inputFile)) : null;
                        if (stagedBytes != null) {
                            MidiFixer.saveBytesToFile(entry.inputFile, outPath, stagedBytes, false);
                            affectedFiles++;
                            totalFixes++;
                            publish(new RowResult(modelRow, entry, displayPath, "Corretto", 1,
                                    "Modifiche applicate salvate su disco"));
                        } else {
                            MidiFixer.Result res = MidiFixer.fixFile(entry.inputFile, outPath, options);
                            if (res.validMidi && res.wordBoxQuestionMarks) {
                                wordBoxQFiles++;
                            }
                            if (!res.validMidi) {
                                errorFiles++;
                                publish(new RowResult(modelRow, entry, displayPath, "Errore", 0, res.error));
                            } else if (res.modified()) {
                                affectedFiles++;
                                totalFixes += res.totalFixes();
                                String status = dryRun ? "Da correggere" : "Corretto";
                                publish(new RowResult(modelRow, entry, displayPath, status, res.totalFixes(),
                                        CommandLine.formatDetails(res)));
                            } else if (res.wordBoxQuestionMarks) {
                                publish(new RowResult(modelRow, entry, displayPath, "WORDBOX (?)", 0,
                                        "WORDBOX mascherato con '?' (usa 'Incastra testo WORDBOX...')"
                                                + (res.riffMidi ? " [RIFF-MIDI]" : "")));
                            } else if (res.unsyncedSingleText) {
                                publish(new RowResult(modelRow, entry, displayPath, "OK", 0,
                                        "Solo 1 riga di testo non sincronizzata (ignorato)"
                                                + (res.riffMidi ? " [RIFF-MIDI]" : "")));
                            } else {
                                publish(new RowResult(modelRow, entry, displayPath, "OK", 0,
                                        res.riffMidi ? "Nessun doppio a capo [RIFF-MIDI]" : "Nessun doppio a capo"));
                            }
                        }
                    } catch (IOException e) {
                        errorFiles++;
                        publish(new RowResult(modelRow, entry, displayPath, "Errore", 0, e.getMessage()));
                    }

                    processedFiles++;
                    final int done = processedFiles;
                    SwingUtilities.invokeLater(() -> {
                        progressBar.setValue(done);
                        progressBar.setString(done + " / " + totalFiles);
                    });
                }
                return null;
            }

            @Override
            protected void process(List<RowResult> chunks) {
                for (RowResult r : chunks) {
                    if (!dryRun && !"Errore".equals(r.status) && r.entry != null) {
                        Path norm = normalizePathKey(r.entry.inputFile);
                        stagedEdits.remove(norm);
                        stagedUndoHistory.remove(norm);
                    }
                    if (r.modelRow >= 0 && r.modelRow < tableModel.getRowCount()) {
                        tableModel.setValueAt(r.status, r.modelRow, 1);
                        tableModel.setValueAt(Integer.valueOf(r.fixes), r.modelRow, 2);
                        tableModel.setValueAt(r.details, r.modelRow, 3);
                    } else {
                        rowEntries.add(r.entry);
                        tableModel.addRow(new Object[]{r.file, r.status, Integer.valueOf(r.fixes), r.details});
                    }
                }
            }

            @Override
            protected void done() {
                setBusy(false);
                progressBar.setIndeterminate(false);
                if (fatalError != null) {
                    progressBar.setString("Errore");
                    statusLabel.setText("Errore: " + fatalError);
                    JOptionPane.showMessageDialog(MidiNewlineFixer.this,
                            fatalError, APP_TITLE, JOptionPane.ERROR_MESSAGE);
                    return;
                }
                if (totalFiles == 0) {
                    progressBar.setValue(0);
                    progressBar.setString("0 file");
                    statusLabel.setText("Nessun file corrispondente trovato.");
                    return;
                }
                String state = isCancelled() ? "Interrotto"
                        : (dryRun ? "Analisi completata"
                        : (fixSelectedOnly ? "Completato (selezionati)" : "Completato"));
                String affectedLabel = dryRun ? "da correggere" : "corretti";
                statusLabel.setText(state + " — Totale: " + processedFiles + "/" + totalFiles
                        + " | " + affectedLabel + ": " + affectedFiles
                        + " | Correzioni: " + totalFixes
                        + (wordBoxQFiles > 0 ? " | WORDBOX (?): " + wordBoxQFiles : "")
                        + " | Errori: " + errorFiles);
                if (resultsTable.getRowCount() > 0) {
                    if (!fixSelectedOnly && resultsTable.getSelectedRow() < 0) {
                        resultsTable.setRowSelectionInterval(0, 0);
                    } else {
                        previewSelectedRow(true);
                    }
                }
                updateFixButtonLabel();
            }
        };
        activeWorker.execute();
    }

    private MidiFixer.InputLyricSource selectedInputSource() {
        int idx = cmbInputSource.getSelectedIndex();
        if (idx == 1) return MidiFixer.InputLyricSource.WORDBOX;
        if (idx == 2) return MidiFixer.InputLyricSource.TUNE1000;
        if (idx == 3) return MidiFixer.InputLyricSource.SOFT_KARAOKE;
        if (idx == 4) return MidiFixer.InputLyricSource.SOLTON;
        if (idx == 5) return MidiFixer.InputLyricSource.GENERALMUSIC_WX;
        if (idx == 6) return MidiFixer.InputLyricSource.YAMAHA_XF;
        if (idx == 7) return MidiFixer.InputLyricSource.LYRIC;
        if (idx == 8) return MidiFixer.InputLyricSource.TEXT;
        return MidiFixer.InputLyricSource.AUTO;
    }

    private MidiFixer.OutputLyricFormat selectedOutputFormat() {
        int idx = cmbOutputFormat.getSelectedIndex();
        if (idx == 1) return MidiFixer.OutputLyricFormat.TUNE1000;
        if (idx == 2) return MidiFixer.OutputLyricFormat.SOFT_KARAOKE;
        if (idx == 3) return MidiFixer.OutputLyricFormat.SOLTON;
        if (idx == 4) return MidiFixer.OutputLyricFormat.GENERALMUSIC_WX;
        if (idx == 5) return MidiFixer.OutputLyricFormat.WORDBOX;
        if (idx == 6) return MidiFixer.OutputLyricFormat.YAMAHA_XF;
        if (idx == 7) return MidiFixer.OutputLyricFormat.LYRIC;
        if (idx == 8) return MidiFixer.OutputLyricFormat.TEXT;
        return MidiFixer.OutputLyricFormat.KEEP;
    }

    private MidiFixer.Options buildCurrentOptions(boolean dryRun) {
        MidiFixer.Options options = new MidiFixer.Options();
        options.targetByte = MidiFixer.CR;
        options.fixLyric = chkLyric.isSelected();
        options.fixText = chkText.isSelected();
        options.fixCrossEvent = chkCrossEvent.isSelected();
        options.collapseDuplicates = true;
        options.stripLeadingNewlines = true;
        options.autoInsertNewlines = chkAutoNewline.isSelected();
        options.autoNewlineMaxChars = ((Number) spnMaxChars.getValue()).intValue();
        options.autoNewlineGapMs = ((Number) spnGapMs.getValue()).intValue();
        options.inputSource = selectedInputSource();
        options.outputFormat = selectedOutputFormat();
        options.uppercaseOutput = chkUppercase.isSelected();
        options.accentsToApostrophe = chkAccentsToApostrophe.isSelected();
        options.dryRun = dryRun;
        options.createBackup = false;
        return options;
    }

    private static Path normalizePathKey(Path p) {
        return p.toAbsolutePath().normalize();
    }

    private boolean hasStagedUndo(Path file) {
        if (file == null) {
            return false;
        }
        Deque<byte[]> hist = stagedUndoHistory.get(normalizePathKey(file));
        return hist != null && !hist.isEmpty();
    }

    private boolean applyEditedPreview(Path file, byte[] editedMidiBytes) {
        if (busy || file == null || editedMidiBytes == null) {
            return false;
        }
        Path norm = normalizePathKey(file);
        Deque<byte[]> hist = stagedUndoHistory.get(norm);
        if (hist == null) {
            hist = new ArrayDeque<byte[]>();
            stagedUndoHistory.put(norm, hist);
        }
        byte[] prev = stagedEdits.get(norm);
        hist.push(prev != null ? prev : STAGED_ORIGINAL_SENTINEL);
        stagedEdits.put(norm, editedMidiBytes);

        for (int i = 0; i < rowEntries.size() && i < tableModel.getRowCount(); i++) {
            if (normalizePathKey(rowEntries.get(i).inputFile).equals(norm)) {
                tableModel.setValueAt("Modificato", i, 1);
                tableModel.setValueAt("Modifiche applicate (clicca Elabora/Salva per salvare)", i, 3);
                break;
            }
        }
        String name = (file.getFileName() != null) ? file.getFileName().toString() : file.toString();
        statusLabel.setText("Modifiche applicate in memoria per: " + name
                + " — clicca 'Elabora/Salva' per salvare su disco (oppure 'Undo' per annullare).");
        CommandLine.FileEntry entry = (previewedEntry != null && normalizePathKey(previewedEntry.inputFile).equals(norm))
                ? previewedEntry
                : new CommandLine.FileEntry(file, null);
        updatePreview(entry, true);
        return true;
    }

    private boolean undoStagedPreview(Path file) {
        if (busy || file == null) {
            return false;
        }
        Path norm = normalizePathKey(file);
        Deque<byte[]> hist = stagedUndoHistory.get(norm);
        if (hist == null || hist.isEmpty()) {
            return false;
        }
        byte[] prev = hist.pop();
        if (prev == STAGED_ORIGINAL_SENTINEL) {
            stagedEdits.remove(norm);
            if (hist.isEmpty()) {
                stagedUndoHistory.remove(norm);
            }
            for (int i = 0; i < rowEntries.size() && i < tableModel.getRowCount(); i++) {
                if (normalizePathKey(rowEntries.get(i).inputFile).equals(norm)) {
                    tableModel.setValueAt("Da correggere", i, 1);
                    tableModel.setValueAt("Modifiche annullate (ripristinato originale)", i, 3);
                    break;
                }
            }
            statusLabel.setText("Undo: ripristinato il testo originale del file.");
        } else {
            stagedEdits.put(norm, prev);
            statusLabel.setText("Undo: ripristinata la versione applicata precedente.");
        }
        CommandLine.FileEntry entry = (previewedEntry != null && normalizePathKey(previewedEntry.inputFile).equals(norm))
                ? previewedEntry
                : new CommandLine.FileEntry(file, null);
        updatePreview(entry, true);
        return true;
    }

    private boolean confirmDiscardStagedEdits() {
        if (stagedEdits.isEmpty()) {
            return true;
        }
        int n = stagedEdits.size();
        int choice = JOptionPane.showConfirmDialog(
                this,
                "Ci sono modifiche applicate ma non ancora salvate su disco per "
                        + (n == 1 ? "1 file" : (n + " file"))
                        + ".\nVuoi scartarle?",
                APP_TITLE,
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE);
        return choice == JOptionPane.YES_OPTION;
    }

    private void previewSelectedRow() {
        previewSelectedRow(false);
    }

    private void previewSelectedRow(boolean force) {
        int viewRow = resultsTable.getSelectionModel().getLeadSelectionIndex();
        if (viewRow < 0 || viewRow >= resultsTable.getRowCount() || !resultsTable.isRowSelected(viewRow)) {
            viewRow = resultsTable.getSelectedRow();
        }
        if (viewRow >= 0 && viewRow < resultsTable.getRowCount()) {
            int modelRow = resultsTable.convertRowIndexToModel(viewRow);
            if (modelRow >= 0 && modelRow < rowEntries.size()) {
                CommandLine.FileEntry target = rowEntries.get(modelRow);
                if (!force && previewedEntry != null && target.inputFile.equals(previewedEntry.inputFile)) {
                    return;
                }
                updatePreview(target, force);
            }
        }
    }

    private boolean confirmDiscardPreviewEdits() {
        if (!previewPanel.hasUnsavedEdits()) {
            return true;
        }
        int choice = JOptionPane.showConfirmDialog(
                this,
                "Ci sono modifiche non salvate nel pannello Dopo.\nVuoi scartarle?",
                APP_TITLE,
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE);
        return choice == JOptionPane.YES_OPTION;
    }

    private void updatePreview(Path file) {
        updatePreview(new CommandLine.FileEntry(file, null), false);
    }

    private void updatePreview(CommandLine.FileEntry entry) {
        updatePreview(entry, false);
    }

    private void updatePreview(CommandLine.FileEntry entry, boolean force) {
        if (!force && !confirmDiscardPreviewEdits()) {
            return;
        }
        Path file = entry.inputFile;
        previewedEntry = entry;
        if (!chkLyric.isSelected() && !chkText.isSelected()
                && selectedInputSource() != MidiFixer.InputLyricSource.WORDBOX) {
            previewPanel.showError(file, "Attiva almeno uno tra Lyric (FF 05) e Text (FF 01), oppure seleziona WORDBOX.");
            return;
        }
        MidiFixer.Options options = buildCurrentOptions(true);
        try {
            byte[] data = java.nio.file.Files.readAllBytes(file);
            byte[] staged = stagedEdits.get(normalizePathKey(file));
            MidiFixer.PreviewData preview = (staged != null)
                    ? MidiFixer.buildPreviewWithStagedAfter(data, staged, options)
                    : MidiFixer.buildPreview(data, options);
            if (!preview.fixResult.validMidi) {
                previewPanel.showError(file, "File non valido: " + preview.fixResult.error);
                return;
            }
            previewPanel.showPreview(file, preview, staged != null);
        } catch (IOException ex) {
            previewPanel.showError(file, "Errore lettura file: " + ex.getMessage());
        }
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        btnAnalyze.setEnabled(!busy);
        btnFix.setEnabled(!busy);
        btnStop.setEnabled(busy);
        btnBrowseFile.setEnabled(!busy);
        btnBrowseDir.setEnabled(!busy);
        btnBrowseOut.setEnabled(!busy);
        btnClearOut.setEnabled(!busy);
        sourceField.setEnabled(!busy);
        outputDirField.setEnabled(!busy);
        extField.setEnabled(!busy);
        chkLyric.setEnabled(!busy);
        chkText.setEnabled(!busy);
        chkCrossEvent.setEnabled(!busy);
        chkRecursive.setEnabled(!busy);
        chkAutoNewline.setEnabled(!busy);
        spnMaxChars.setEnabled(!busy && chkAutoNewline.isSelected());
        spnGapMs.setEnabled(!busy && chkAutoNewline.isSelected());
        cmbInputSource.setEnabled(!busy);
        cmbOutputFormat.setEnabled(!busy);
        chkUppercase.setEnabled(!busy);
        chkAccentsToApostrophe.setEnabled(!busy);
        resultsTable.setEnabled(!busy);
        previewPanel.setEditingLocked(busy);
    }

    private static final class StatusCellRenderer extends DefaultTableCellRenderer {
        private static final Color COLOR_FIXED = new Color(0, 128, 0);
        private static final Color COLOR_MODIFIED = new Color(0, 95, 190);
        private static final Color COLOR_PENDING = new Color(180, 95, 0);
        private static final Color COLOR_WORDBOX_Q = new Color(140, 0, 180);
        private static final Color COLOR_ERROR = new Color(190, 0, 0);
        private static final Color COLOR_OK = new Color(90, 90, 90);

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                       boolean hasFocus, int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            if (!isSelected && value != null) {
                String s = value.toString();
                if ("Corretto".equals(s)) {
                    c.setForeground(COLOR_FIXED);
                } else if ("Modificato".equals(s)) {
                    c.setForeground(COLOR_MODIFIED);
                } else if ("Da correggere".equals(s)) {
                    c.setForeground(COLOR_PENDING);
                } else if ("WORDBOX (?)".equals(s)) {
                    c.setForeground(COLOR_WORDBOX_Q);
                } else if ("Errore".equals(s)) {
                    c.setForeground(COLOR_ERROR);
                } else {
                    c.setForeground(COLOR_OK);
                }
            }
            return c;
        }
    }

    public static void main(String[] args) {
        if (args != null && args.length > 0) {
            int code = CommandLine.run(args);
            System.exit(code);
            return;
        }

        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {}
            new MidiNewlineFixer().setVisible(true);
        });
    }
}
