import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import javax.sound.midi.MetaMessage;
import javax.sound.midi.MidiEvent;
import javax.sound.midi.MidiMessage;
import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequence;
import javax.sound.midi.ShortMessage;
import javax.sound.midi.SysexMessage;
import javax.sound.midi.Track;

/**
 * Self-contained unit and integration tests for MidiFixer and CommandLine.
 */
public class MidiFixerTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testIntraEventCrAndLf();
        testStandaloneNewlinesUntouched();
        testOtherMetaEventsUntouched();
        testCrossEventBoundaryAndTiming();
        testCrossEventDoublePairGuard();
        testLeadingCollapsedPairDoesNotEatPrevStandalone();
        testVlqLengthShrink128To127();
        testRunningStatusAndNonMTrkChunkPreserved();
        testRiffMidiContainerAndPadding();
        testCliDryRunBackupAndOutDir();
        testCliMissingValueAndOutputCollision();
        testBuildPreviewBeforeAndAfter();
        testCollapseDuplicateCrAndLf();
        testStripLeadingNewlines();
        testHideChordsByDefault();
        testApplyEditedEventsPreservesTimingAndChords();
        testSplitAndMergeSyllableEventsPreserveTimingAndRunningStatus();
        testCollapseNewlinesAcrossSpacesMixedMetaAndChords();
        testSpacedChordsAndCrossEventCollapse();
        testAutoConvertFormat1ToFormat0();
        testFormat0PreservesMidiPortAndSkipsTruncatedMerge();
        testStripAllRightsReservedFirstLine();
        testStripLeadingSpacesAtLineStarts();
        testExtractMidiNotesAndSyllableRetiming();
        testAutoInsertNewlinesByLengthAndTimeGap();
        testImportExportLyricsAndReplaceSyllables();
        testWordBoxPriorityAndOutputFormats();
        testUppercaseOutputOption();
        testWordBoxQuestionMarkTextFitting();
        testKaraokeSlashAndBackslashNewlines();
        testWordBoxExportEditingRetimingAndSyncChords();
        testMixageKaraokeFormatsInputAndOutput();
        testReviewFixesAndGeneralmusicWxUnderscore();
        testPreviewPanelUndoUntilSave();
        testWordBoxEditRecalculatesCc31();
        testAccentsToApostropheOption();
        testFreeTextInsertionStartAndEnd();
        testSingleUnsyncedTextEventIgnored();
        testSplitAndMergeSyllablesEdits();
        testGenericMidiEditorModel();
        testChordEditorGridAndBarSheetImportExport();
        testImportPipeSyllablesAndBracketChords();
        System.out.println("ALL " + passed + " TESTS PASSED.");
    }

    private static void testIntraEventCrAndLf() throws Exception {
        byte[] lyricSmf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Prima riga\r\nSeconda riga\n\rTerza".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        byte[] textSmf = buildSmf(buildTrack(
                metaEvent(10, 0x01, "Testo\r\nA capo".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x01, "Seconda sillaba".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));

        // Default target = 0D (CR)
        MidiFixer.Options optCr = new MidiFixer.Options();
        MidiFixer.Result resCr = MidiFixer.fixBytes(lyricSmf, optCr);
        assertTrue(resCr.validMidi, "validMidi");
        assertEquals(2, resCr.lyricFixes, "lyricFixes CR");
        assertEquals(0, resCr.crossEventFixes, "crossEventFixes");
        assertTrue(resCr.modified(), "modified CR");
        Sequence seqCr = MidiSystem.getSequence(new ByteArrayInputStream(resCr.outputBytes));
        assertEquals("Prima riga\rSeconda riga\rTerza", metaText(seqCr.getTracks()[0].get(0)), "lyric CR");

        MidiFixer.Result resTextCr = MidiFixer.fixBytes(textSmf, optCr);
        assertEquals(1, resTextCr.textFixes, "textFixes CR");
        Sequence seqTextCr = MidiSystem.getSequence(new ByteArrayInputStream(resTextCr.outputBytes));
        assertEquals("Testo\rA capo", metaText(seqTextCr.getTracks()[0].get(0)), "text CR");

        // Target = 0A (LF)
        MidiFixer.Options optLf = new MidiFixer.Options();
        optLf.targetByte = MidiFixer.LF;
        MidiFixer.Result resLf = MidiFixer.fixBytes(lyricSmf, optLf);
        assertEquals(2, resLf.lyricFixes, "lyricFixes LF");
        Sequence seqLf = MidiSystem.getSequence(new ByteArrayInputStream(resLf.outputBytes));
        assertEquals("Prima riga\nSeconda riga\nTerza", metaText(seqLf.getTracks()[0].get(0)), "lyric LF");

        MidiFixer.Result resTextLf = MidiFixer.fixBytes(textSmf, optLf);
        assertEquals(1, resTextLf.textFixes, "textFixes LF");
        Sequence seqTextLf = MidiSystem.getSequence(new ByteArrayInputStream(resTextLf.outputBytes));
        assertEquals("Testo\nA capo", metaText(seqTextLf.getTracks()[0].get(0)), "text LF");

        // Disable Text
        MidiFixer.Options optOnlyLyric = new MidiFixer.Options();
        optOnlyLyric.fixText = false;
        MidiFixer.Result resOnlyLyric = MidiFixer.fixBytes(textSmf, optOnlyLyric);
        assertEquals(0, resOnlyLyric.textFixes, "onlyLyric textFixes");

        passed++;
    }

    private static void testStandaloneNewlinesUntouched() throws Exception {
        // Standalone CR stays untouched; standalone LF is converted to CR by default
        byte[] onlyCr = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Riga1\rRiga2\rRiga3".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.Result resCr = MidiFixer.fixBytes(onlyCr, new MidiFixer.Options());
        assertTrue(resCr.validMidi, "validMidi");
        assertEquals(0, resCr.totalFixes(), "no fixes on standalone CR");
        assertTrue(!resCr.modified(), "not modified");

        byte[] withLf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Riga1\rRiga2\nRiga3".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.Result resLf = MidiFixer.fixBytes(withLf, new MidiFixer.Options());
        assertEquals(1, resLf.totalFixes(), "standalone LF converted to CR");
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(resLf.outputBytes));
        assertEquals("Riga1\rRiga2\rRiga3", metaText(seq.getTracks()[0].get(0)), "LF became CR");
        passed++;
    }

    private static void testOtherMetaEventsUntouched() {
        byte[] track = buildTrack(
                metaEvent(0, 0x03, "TrackName\r\nLine2".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] smf = buildSmf(track);
        MidiFixer.Result res = MidiFixer.fixBytes(smf, new MidiFixer.Options());
        assertTrue(res.validMidi, "validMidi");
        assertEquals(0, res.totalFixes(), "TrackName untouched");
        passed++;
    }

    private static void testCrossEventBoundaryAndTiming() throws Exception {
        // Tick 100: Lyric "Ciao\r"
        // Tick 150: Note On (delta 50)
        // Tick 200: Lyric "\n" (becomes empty -> removed, its delta 50 folded into next event!)
        // Tick 260: Note Off (delta 60 -> becomes delta 110, still at tick 260!)
        // Tick 300: Lyric "\n" (LF)
        // Tick 340: Lyric "\rMondo" (CR) -> with target=CR, previous "\n" removed, delta 40 folded into "\rMondo"
        byte[] track = buildTrack(
                metaEvent(100, 0x05, "Ciao\r".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(50, new byte[]{(byte) 0x90, 60, 100}),
                metaEvent(50, 0x05, "\n".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(60, new byte[]{(byte) 0x80, 60, 0}),
                metaEvent(40, 0x05, "\n".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(40, 0x05, "\rMondo".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        );
        byte[] smf = buildSmf(track);

        MidiFixer.Options noDup = new MidiFixer.Options();
        noDup.collapseDuplicates = false;
        MidiFixer.Result res = MidiFixer.fixBytes(smf, noDup);
        assertTrue(res.validMidi, "validMidi");
        assertEquals(2, res.lyricFixes, "2 cross-event lyric fixes (noDup)");
        assertEquals(2, res.crossEventFixes, "2 cross-event fixes (noDup)");

        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(res.outputBytes));
        Track t = seq.getTracks()[0];
        // Remaining events: Lyric "Ciao\r" (100), NoteOn (150), NoteOff (260), Lyric "\rMondo" (340), EOT (350)
        assertEquals(5, t.size(), "track event count");
        assertEquals(100L, t.get(0).getTick(), "tick 0");
        assertEquals("Ciao\r", metaText(t.get(0)), "lyric 0");
        assertEquals(150L, t.get(1).getTick(), "note on tick");
        assertEquals(260L, t.get(2).getTick(), "note off tick preserved");
        assertEquals(340L, t.get(3).getTick(), "lyric 2 tick preserved");
        assertEquals("\rMondo", metaText(t.get(3)), "lyric 2 text");
        assertEquals(350L, t.get(4).getTick(), "eot tick preserved");

        // With collapseDuplicates=true (default), all 4 consecutive newlines (\r, \n, \n, \r) reduce to 1 CR
        MidiFixer.Result resDup = MidiFixer.fixBytes(smf, new MidiFixer.Options());
        assertEquals(3, resDup.lyricFixes, "3 cross-event lyric fixes (default)");
        Sequence seqDup = MidiSystem.getSequence(new ByteArrayInputStream(resDup.outputBytes));
        Track tDup = seqDup.getTracks()[0];
        assertEquals("Ciao\r", metaText(tDup.get(0)), "dup lyric 0");
        assertEquals("Mondo", metaText(tDup.get(3)), "dup lyric 2 stripped leading CR");
        assertEquals(340L, tDup.get(3).getTick(), "dup lyric 2 tick preserved");
        assertEquals(350L, tDup.get(4).getTick(), "dup eot tick preserved");

        // Verify disabling cross-event does 0 cross-event fixes (still converts standalone LF to CR)
        MidiFixer.Options noCross = new MidiFixer.Options();
        noCross.fixCrossEvent = false;
        MidiFixer.Result resNoCross = MidiFixer.fixBytes(smf, noCross);
        assertEquals(0, resNoCross.crossEventFixes, "noCross crossEventFixes");
        assertEquals(2, resNoCross.lyricFixes, "noCross standalone LF->CR");

        passed++;
    }

    private static void testCrossEventDoublePairGuard() throws Exception {
        // Event 1: "A\r", Event 2: "\n", Event 3: "\nB"
        // Pair (1,2) collapses to "A\r"; Event 3's "\n" must NOT also be eaten!
        byte[] track = buildTrack(
                metaEvent(0, 0x05, "A\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\n".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\nB".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] smf = buildSmf(track);
        MidiFixer.Options noDup = new MidiFixer.Options();
        noDup.collapseDuplicates = false;
        MidiFixer.Result res = MidiFixer.fixBytes(smf, noDup);
        assertEquals(1, res.crossEventFixes, "only 1 cross-event fix when collapseDuplicates=false");
        assertEquals(2, res.lyricFixes, "1 cross-event + 1 LF->CR when collapseDuplicates=false");
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(res.outputBytes));
        Track t = seq.getTracks()[0];
        assertEquals("A\r", metaText(t.get(0)), "ev 0");
        assertEquals("\rB", metaText(t.get(1)), "ev 1 LF converted to CR");
        assertEquals(20L, t.get(1).getTick(), "ev 1 tick");

        // With collapseDuplicates=true (default), all 3 consecutive newlines collapse to one CR
        MidiFixer.Result resDup = MidiFixer.fixBytes(smf, new MidiFixer.Options());
        assertEquals(2, resDup.lyricFixes, "2 fixes when collapseDuplicates=true");
        Sequence seqDup = MidiSystem.getSequence(new ByteArrayInputStream(resDup.outputBytes));
        Track tDup = seqDup.getTracks()[0];
        assertEquals("A\r", metaText(tDup.get(0)), "dup ev 0");
        assertEquals("B", metaText(tDup.get(1)), "dup ev 1 stripped leading LF");
        assertEquals(20L, tDup.get(1).getTick(), "dup ev 1 tick");
        passed++;
    }

    private static void testVlqLengthShrink128To127() throws Exception {
        byte[] payload = new byte[128];
        Arrays.fill(payload, (byte) 'X');
        payload[126] = 0x0D;
        payload[127] = 0x0A;
        byte[] track = buildTrack(metaEvent(0, 0x05, payload), endOfTrack(0));
        byte[] smf = buildSmf(track);

        MidiFixer.Result res = MidiFixer.fixBytes(smf, new MidiFixer.Options());
        assertEquals(1, res.lyricFixes, "1 fix");
        // Length went 128->127 (1 byte payload + 1 byte VLQ = 2 bytes smaller)
        assertEquals(smf.length - 2, res.outputBytes.length, "vlq shrunk by 1 byte too");

        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(res.outputBytes));
        byte[] fixedPayload = ((MetaMessage) seq.getTracks()[0].get(0).getMessage()).getData();
        assertEquals(127, fixedPayload.length, "fixed payload len 127");
        assertEquals(0x0D, fixedPayload[126] & 0xFF, "ends with CR");
        passed++;
    }

    private static void testRunningStatusAndNonMTrkChunkPreserved() {
        // Track with running status notes + lyric with CRLF
        byte[] track = buildTrack(
                rawEvent(0, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(10, new byte[]{64, 100}), // running status 0x90
                metaEvent(5, 0x05, "Hi\r\n".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(10, new byte[]{60, 0}),   // running status after meta
                endOfTrack(0)
        );
        byte[] smf = buildSmf(track);

        // Append a Yamaha-style CASM chunk verbatim
        byte[] casmPayload = new byte[]{0x01, 0x02, 0x03, 0x0D, 0x0A, 0x04};
        ByteArrayOutputStream withCasm = new ByteArrayOutputStream();
        withCasm.write(smf, 0, smf.length);
        withCasm.write('C'); withCasm.write('A'); withCasm.write('S'); withCasm.write('M');
        writeBE32(withCasm, casmPayload.length);
        withCasm.write(casmPayload, 0, casmPayload.length);
        byte[] styleBytes = withCasm.toByteArray();

        MidiFixer.Result res = MidiFixer.fixBytes(styleBytes, new MidiFixer.Options());
        assertTrue(res.validMidi, "valid style");
        assertEquals(1, res.lyricFixes, "1 lyric fix");
        assertEquals(styleBytes.length - 1, res.outputBytes.length, "1 byte shorter");

        // Verify CASM chunk at the end is untouched byte-for-byte
        int tailLen = 8 + casmPayload.length;
        byte[] origTail = Arrays.copyOfRange(styleBytes, styleBytes.length - tailLen, styleBytes.length);
        byte[] newTail = Arrays.copyOfRange(res.outputBytes, res.outputBytes.length - tailLen, res.outputBytes.length);
        assertTrue(Arrays.equals(origTail, newTail), "CASM chunk preserved verbatim");
        passed++;
    }

    private static void testRiffMidiContainerAndPadding() throws Exception {
        byte[] track = buildTrack(
                metaEvent(0, 0x05, "Line1\r\nLine2".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] smf = buildSmf(track);

        // Build RIFF RMID with 'data' chunk + 'INFO' chunk
        byte[] infoPayload = "TestInfo".getBytes(StandardCharsets.ISO_8859_1); // 8 bytes
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write('R'); body.write('M'); body.write('I'); body.write('D');
        body.write('d'); body.write('a'); body.write('t'); body.write('a');
        writeLE32(body, smf.length);
        body.write(smf, 0, smf.length);
        if ((smf.length & 1) == 1) {
            body.write(0);
        }
        body.write('I'); body.write('N'); body.write('F'); body.write('O');
        writeLE32(body, infoPayload.length);
        body.write(infoPayload, 0, infoPayload.length);

        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream riff = new ByteArrayOutputStream();
        riff.write('R'); riff.write('I'); riff.write('F'); riff.write('F');
        writeLE32(riff, bodyBytes.length);
        riff.write(bodyBytes, 0, bodyBytes.length);
        byte[] rmi = riff.toByteArray();

        MidiFixer.Result res = MidiFixer.fixBytes(rmi, new MidiFixer.Options());
        assertTrue(res.validMidi, "valid rmi");
        assertTrue(res.riffMidi, "is riffMidi");
        assertEquals(1, res.lyricFixes, "1 lyric fix in rmi");

        // Re-parse fixed RIFF-MIDI to verify structure is valid and has 0 remaining fixes
        MidiFixer.Result res2 = MidiFixer.fixBytes(res.outputBytes, new MidiFixer.Options());
        assertTrue(res2.validMidi, "fixed rmi still valid");
        assertEquals(0, res2.totalFixes(), "fixed rmi has 0 remaining fixes");

        // Verify INFO chunk is still intact at the end
        String tail = new String(res.outputBytes, res.outputBytes.length - 12, 12, StandardCharsets.ISO_8859_1);
        assertTrue(tail.endsWith("TestInfo"), "INFO chunk intact");
        passed++;
    }

    private static void testCliDryRunBackupAndOutDir() throws Exception {
        Path tmpDir = Files.createTempDirectory("mnf-test-");
        Path outDir = Files.createTempDirectory("mnf-out-");
        try {
            byte[] track = buildTrack(
                    metaEvent(0, 0x05, "Uno\r\nDue".getBytes(StandardCharsets.ISO_8859_1)),
                    endOfTrack(0)
            );
            byte[] smf = buildSmf(track);
            Path mid = tmpDir.resolve("song.kar");
            Files.write(mid, smf);

            // 1. Dry-run must not modify file
            int rc1 = CommandLine.run(new String[]{"-dry-run", "-q", tmpDir.toString()});
            assertEquals(0, rc1, "cli dry-run exit 0");
            assertTrue(Arrays.equals(smf, Files.readAllBytes(mid)), "dry-run did not modify file");

            // 2. Output dir writes fixed file to outDir and leaves original untouched
            int rc2 = CommandLine.run(new String[]{"-out", outDir.toString(), "-q", tmpDir.toString()});
            assertEquals(0, rc2, "cli outDir exit 0");
            assertTrue(Arrays.equals(smf, Files.readAllBytes(mid)), "outDir left original untouched");
            Path outMid = outDir.resolve("song.kar");
            assertTrue(Files.exists(outMid), "outDir file created");
            assertEquals(0, MidiFixer.fixBytes(Files.readAllBytes(outMid), new MidiFixer.Options()).totalFixes(),
                    "outDir file is fixed");

            // 3. In-place with -backup creates .bak and fixes original
            int rc3 = CommandLine.run(new String[]{"-backup", "-q", mid.toString()});
            assertEquals(0, rc3, "cli backup exit 0");
            Path bak = tmpDir.resolve("song.kar.bak");
            assertTrue(Files.exists(bak), ".bak created");
            assertTrue(Arrays.equals(smf, Files.readAllBytes(bak)), ".bak matches original");
            assertEquals(0, MidiFixer.fixBytes(Files.readAllBytes(mid), new MidiFixer.Options()).totalFixes(),
                    "in-place file fixed");
        } finally {
            deleteTree(tmpDir);
            deleteTree(outDir);
        }
        passed++;
    }

    private static void testLeadingCollapsedPairDoesNotEatPrevStandalone() throws Exception {
        // Event 1 ends with standalone LF ("\n"); Event 2 starts with CRLF ("\r\nB").
        // Event 2 collapses "\r\n" -> "\r", which must NOT then pair with Event 1's standalone "\n".
        byte[] track = buildTrack(
                metaEvent(0, 0x05, "A\n".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\r\nB".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] smf = buildSmf(track);
        MidiFixer.Options noDup = new MidiFixer.Options();
        noDup.collapseDuplicates = false;
        MidiFixer.Result res = MidiFixer.fixBytes(smf, noDup);
        assertEquals(2, res.lyricFixes, "LF->CR on ev 0 + CRLF->CR on ev 1");
        assertEquals(0, res.crossEventFixes, "no cross-event fix");
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(res.outputBytes));
        Track t = seq.getTracks()[0];
        assertEquals("A\r", metaText(t.get(0)), "ev 0 standalone LF converted to CR");
        assertEquals("\rB", metaText(t.get(1)), "ev 1 collapsed to CR");
        passed++;
    }

    private static void testCliMissingValueAndOutputCollision() throws Exception {
        Path tmpA = Files.createTempDirectory("mnf-col-a-");
        Path tmpB = Files.createTempDirectory("mnf-col-b-");
        Path outDir = Files.createTempDirectory("mnf-col-out-");
        try {
            byte[] smf = buildSmf(buildTrack(
                    metaEvent(0, 0x05, "Uno\r\nDue".getBytes(StandardCharsets.ISO_8859_1)),
                    endOfTrack(0)
            ));
            Path f1 = tmpA.resolve("dup.mid");
            Path f2 = tmpB.resolve("dup.mid");
            Files.write(f1, smf);
            Files.write(f2, smf);

            // Missing option value before -dry-run must return exit code 2 and leave file untouched
            int rcMissing = CommandLine.run(new String[]{"-ext", "-dry-run", f1.toString()});
            assertEquals(2, rcMissing, "missing -ext value returns 2");
            assertTrue(Arrays.equals(smf, Files.readAllBytes(f1)), "file untouched on arg error");

            // Output collision must return exit code 1 (second file rejected instead of silent overwrite)
            int rcCol = CommandLine.run(new String[]{"-out", outDir.toString(), "-q", f1.toString(), f2.toString()});
            assertEquals(1, rcCol, "output collision returns 1");
        } finally {
            deleteTree(tmpA);
            deleteTree(tmpB);
            deleteTree(outDir);
        }
        passed++;
    }

    private static void testBuildPreviewBeforeAndAfter() {
        byte[] track = buildTrack(
                metaEvent(0, 0x05, "Nel blu\r\ndipinto di blu\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "\nfelice di stare lass\u00f9".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] smf = buildSmf(track);

        MidiFixer.PreviewData p = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        assertTrue(p.fixResult.validMidi, "preview validMidi");
        assertEquals(2, p.fixResult.lyricFixes, "preview lyricFixes");
        assertEquals(1, p.fixResult.crossEventFixes, "preview crossEventFixes");
        // Before: 0D 0A -> two \n (blank line), plus cross-event 0D + 0A -> two \n (blank line)
        assertEquals("Nel blu\n\ndipinto di blu\n\nfelice di stare lass\u00f9", p.beforeText, "beforeText");
        assertEquals(5, p.beforeLines, "beforeLines");
        // After: each pair collapsed to one CR -> single \n
        assertEquals("Nel blu\ndipinto di blu\nfelice di stare lass\u00f9", p.afterText, "afterText");
        assertEquals(3, p.afterLines, "afterLines");
        assertEquals("Nel blu[0D]\n[0A]\ndipinto di blu[0D]\n[0A]\nfelice di stare lass\u00f9",
                p.beforeMarkers, "beforeMarkers");
        assertEquals("Nel blu[0D]\ndipinto di blu[0D]\nfelice di stare lass\u00f9",
                p.afterMarkers, "afterMarkers");
        passed++;
    }

    private static void testCollapseDuplicateCrAndLf() throws Exception {
        // Intra-event 0D 0D, 0A 0A, 0D 0A 0D 0A + cross-event 0D + 0D and 0A + 0A
        byte[] track = buildTrack(
                metaEvent(0, 0x05, "Riga1\r\rRiga2\n\nRiga3\r\n\r\nRiga4\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\rRiga5\n".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\nRiga6".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] smf = buildSmf(track);

        MidiFixer.Result res = MidiFixer.fixBytes(smf, new MidiFixer.Options());
        assertTrue(res.validMidi, "validMidi");
        // Intra: \r\r (1) + \n\n (1) + \r\n\r\n (3) = 5; Cross: \r+\r (1) + \n+\n (1) = 2 -> total 7
        assertEquals(7, res.lyricFixes, "7 total lyric fixes");
        assertEquals(2, res.crossEventFixes, "2 cross-event fixes");

        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(res.outputBytes));
        Track t = seq.getTracks()[0];
        assertEquals("Riga1\rRiga2\rRiga3\rRiga4\r", metaText(t.get(0)), "ev 0");
        assertEquals("Riga5\r", metaText(t.get(1)), "ev 1 (LF+LF -> CR)");
        assertEquals("Riga6", metaText(t.get(2)), "ev 2");

        // Second pass must report 0 fixes
        assertEquals(0, MidiFixer.fixBytes(res.outputBytes, new MidiFixer.Options()).totalFixes(),
                "idempotent second pass");

        // When both Lyric (FF 05) and non-chord Text (FF 01) exist, Lyric wins by priority and Text is removed
        byte[] interleaved = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Riga1\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "Riga2".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\rRiga3".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.PreviewData interPrev = MidiFixer.buildPreview(interleaved, new MidiFixer.Options());
        assertEquals("Riga1\nRiga3", interPrev.afterText, "Lyric priority removes non-chord Text and collapses adjacent CRs");
        passed++;
    }

    private static void testStripLeadingNewlines() throws Exception {
        // Leading standalone newline event + leading \r\n in next event + normal internal \r\n
        byte[] smf = buildSmf(buildTrack(
                metaEvent(50, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "\n\rNel blu\r\ndipinto".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\rVolare".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(5)
        ));

        // Default: stripLeadingNewlines=true and collapseDuplicates=true
        MidiFixer.Result res = MidiFixer.fixBytes(smf, new MidiFixer.Options());
        assertTrue(res.validMidi, "validMidi");
        // Leading: \r (1) + \n\r (2) = 3; internal \r\n (1) -> total 4
        assertEquals(4, res.lyricFixes, "4 total lyric fixes");

        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(res.outputBytes));
        Track t = seq.getTracks()[0];
        // First event removed, its delta (50) folded into next event (50 + 20 = 70)
        assertEquals(70L, t.get(0).getTick(), "leading removed delta folded");
        assertEquals("Nel blu\rdipinto", metaText(t.get(0)), "leading stripped and internal collapsed");
        assertEquals("\rVolare", metaText(t.get(1)), "subsequent newline kept");
        assertEquals(80L, t.get(1).getTick(), "tick 1 preserved");

        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        assertEquals("Nel blu\ndipinto\nVolare", prev.afterText, "preview has no leading blank line");
        assertEquals(3, prev.afterLines, "afterLines = 3");

        // Idempotent second pass
        assertEquals(0, MidiFixer.fixBytes(res.outputBytes, new MidiFixer.Options()).totalFixes(),
                "idempotent second pass");

        // With stripLeadingNewlines=false, leading newlines collapse to 1 CR instead of being removed
        MidiFixer.Options keepLead = new MidiFixer.Options();
        keepLead.stripLeadingNewlines = false;
        MidiFixer.Result resKeep = MidiFixer.fixBytes(smf, keepLead);
        MidiFixer.PreviewData prevKeep = MidiFixer.buildPreview(smf, keepLead);
        assertEquals("\nNel blu\ndipinto\nVolare", prevKeep.afterText, "keepLead keeps 1 leading newline");
        assertTrue(resKeep.totalFixes() > 0, "keepLead still collapses duplicates");

        // A disabled newline-only Text event must NOT block leading newline removal on the first Lyric
        byte[] disabledLead = buildSmf(buildTrack(
                metaEvent(0, 0x01, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\r\nNel blu".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.Options lyricOnly = new MidiFixer.Options();
        lyricOnly.fixText = false;
        MidiFixer.Result resDisabled = MidiFixer.fixBytes(disabledLead, lyricOnly);
        assertEquals(2, resDisabled.lyricFixes, "disabled newline-only Text does not block leading strip");
        Sequence seqDis = MidiSystem.getSequence(new ByteArrayInputStream(resDisabled.outputBytes));
        assertEquals("Nel blu", metaText(seqDis.getTracks()[0].get(1)), "lyric leading newlines stripped");
        passed++;
    }

    private static void testHideChordsByDefault() throws Exception {
        // Track 0: Chords track + inline bracketed chord + Text chord + normal Italian lyric words ("La", "E")
        byte[] chordTrack = buildTrack(
                metaEvent(0, 0x03, "Chords".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "C".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(120, 0x01, "G7".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] lyricTrack = buildTrack(
                metaEvent(0, 0x03, "Lyrics".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "[Am7]".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "^F#m7/B".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "La ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "E ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "vita".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] smf = buildSmf(chordTrack, lyricTrack);
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        assertEquals(4, prev.hiddenChordCount, "4 chord events detected");
        assertEquals("La E vita", prev.afterText, "chords hidden by default, Italian words kept");
        String withChords = MidiFixer.renderPreviewEvents(prev.afterEvents, false, true);
        assertTrue(withChords.contains("[Am7]") && withChords.contains("G7"), "chords shown when enabled");
        passed++;
    }

    private static void testApplyEditedEventsPreservesTimingAndChords() throws Exception {
        byte[] smf = buildSmf(buildTrack(
                metaEvent(50, 0x05, "[C]".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "Nel ".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(30, new byte[]{(byte) 0x90, 60, 100}),
                metaEvent(40, 0x05, "blu\r\ndipinto".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        java.util.Map<Long, byte[]> edits = new java.util.LinkedHashMap<Long, byte[]>();
        for (MidiFixer.PreviewEvent ev : prev.afterEvents) {
            if (!ev.chord) {
                String txt = MidiFixer.renderEventPayload(ev.payload, false);
                if (txt.equals("Nel ")) {
                    edits.put(Long.valueOf(ev.key()), MidiFixer.encodeEditedText("Nel gran "));
                } else {
                    edits.put(Long.valueOf(ev.key()), MidiFixer.encodeEditedText("cielo\ndipinto"));
                }
            }
        }
        byte[] edited = MidiFixer.applyEditedEvents(prev.baseAfterBytes, edits);
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(edited));
        Track t = seq.getTracks()[0];
        assertEquals(50L, t.get(0).getTick(), "chord tick preserved");
        assertEquals("[C]", metaText(t.get(0)), "hidden chord untouched");
        assertEquals(70L, t.get(1).getTick(), "ev1 tick preserved");
        assertEquals("Nel gran ", metaText(t.get(1)), "ev1 edited");
        assertEquals(100L, t.get(2).getTick(), "note tick preserved");
        assertEquals(140L, t.get(3).getTick(), "ev3 tick preserved");
        assertEquals("cielo\rdipinto", metaText(t.get(3)), "ev3 edited with CR");
        assertEquals(150L, t.get(4).getTick(), "eot tick preserved");

        boolean rejected = false;
        try {
            MidiFixer.encodeEditedText("Ciao \u2603");
        } catch (IllegalArgumentException ex) {
            rejected = true;
        }
        assertTrue(rejected, "non-Windows-1252 character rejected instead of '?'");
        passed++;
    }

    private static void testSplitAndMergeSyllableEventsPreserveTimingAndRunningStatus() throws Exception {
        // Tick 0: Lyric "dipinto"
        // Tick 20: Note On (0x90 60 100)
        // Tick 60: Running-status Note On (64 90)
        // Tick 100: Lyric " di "
        // Tick 140: Lyric "blu"
        // Tick 200: End of Track
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "dipinto".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(20, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(40, new byte[]{64, 90}),
                metaEvent(40, 0x05, " di ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(40, 0x05, "blu".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(60)
        ));
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        assertEquals(3, prev.afterEvents.size(), "3 initial lyrics");

        // Split event 0 ("dipinto") -> "di" at tick 0 + inserted "pinto" at midpoint tick 50 (between running-status notes!)
        // Merge event 2 ("blu") into event 1 (" di ") -> " di blu" at tick 100, remove event 2
        java.util.Map<Long, byte[]> overrides = new java.util.LinkedHashMap<Long, byte[]>();
        overrides.put(Long.valueOf(prev.afterEvents.get(0).key()), MidiFixer.encodeEditedText("di"));
        overrides.put(Long.valueOf(prev.afterEvents.get(1).key()), MidiFixer.encodeEditedText(" di blu"));
        java.util.Set<Long> removed = new java.util.LinkedHashSet<Long>();
        removed.add(Long.valueOf(prev.afterEvents.get(2).key()));
        java.util.List<MidiFixer.InsertedEvent> inserted = new java.util.ArrayList<MidiFixer.InsertedEvent>();
        inserted.add(new MidiFixer.InsertedEvent(0, 50L, MidiFixer.META_LYRIC, MidiFixer.encodeEditedText("pinto"), 0));

        byte[] edited = MidiFixer.applyEditedEvents(prev.baseAfterBytes, overrides, removed, inserted);
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(edited));
        Track t = seq.getTracks()[0];
        assertEquals(6, t.size(), "0:di, 20:note60, 50:pinto, 60:note64, 100:' di blu', 200:eot");
        assertEquals(0L, t.get(0).getTick(), "ev0 tick");
        assertEquals("di", metaText(t.get(0)), "ev0 text");
        assertEquals(20L, t.get(1).getTick(), "note 60 tick");
        assertEquals(50L, t.get(2).getTick(), "inserted pinto tick");
        assertEquals("pinto", metaText(t.get(2)), "inserted pinto text");
        assertEquals(60L, t.get(3).getTick(), "running-status note 64 tick preserved");
        assertEquals(0x90, t.get(3).getMessage().getStatus(), "running status materialized after inserted meta");
        assertEquals(64, t.get(3).getMessage().getMessage()[1] & 0xFF, "note 64 pitch");
        assertEquals(100L, t.get(4).getTick(), "merged event tick");
        assertEquals(" di blu", metaText(t.get(4)), "merged event text");
        assertEquals(200L, t.get(5).getTick(), "eot tick preserved after merge");

        // Same-tick split: "abcd" then "ef" both at tick 0 -> splitting "abcd" must produce "ab", "cd", "ef"
        byte[] sameTick = buildSmf(buildTrack(
                metaEvent(0, 0x05, "abcd".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "ef".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData stPrev = MidiFixer.buildPreview(sameTick, new MidiFixer.Options());
        java.util.Map<Long, byte[]> stOv = new java.util.LinkedHashMap<Long, byte[]>();
        stOv.put(Long.valueOf(stPrev.afterEvents.get(0).key()), MidiFixer.encodeEditedText("ab"));
        java.util.List<MidiFixer.InsertedEvent> stIns = new java.util.ArrayList<MidiFixer.InsertedEvent>();
        stIns.add(new MidiFixer.InsertedEvent(0, 0L, MidiFixer.META_LYRIC, MidiFixer.encodeEditedText("cd"),
                0, stPrev.afterEvents.get(0).eventIndex));
        byte[] stEdited = MidiFixer.applyEditedEvents(stPrev.baseAfterBytes, stOv, null, stIns);
        Sequence stSeq = MidiSystem.getSequence(new ByteArrayInputStream(stEdited));
        Track stTrack = stSeq.getTracks()[0];
        assertEquals("ab", metaText(stTrack.get(0)), "same-tick ev0");
        assertEquals("cd", metaText(stTrack.get(1)), "same-tick split stays before next same-tick lyric");
        assertEquals("ef", metaText(stTrack.get(2)), "same-tick ev1");
        passed++;
    }

    private static void testCollapseNewlinesAcrossSpacesMixedMetaAndChords() throws Exception {
        // Real-world karaoke cases that previously left 2+ consecutive 0D/0A:
        // 1. Leading spaces + 0D 0A before first lyric (and chord before first lyric)
        // 2. Intra-event 0D 20 0D and 0D 0A 20 20 0D 0A
        // 3. Cross-event Lyric "Ciao\r" -> Text "\r" -> Lyric " " -> Lyric "[Am]" -> Lyric "\r\nMondo"
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "[C]".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "  \r\n".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Riga1\r \r\nRiga2\r\n  \r\n  Riga3\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, " ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "[Am7]".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\r\nMondo".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        assertEquals("Riga1\nRiga2\nRiga3\nMondo", prev.afterText, "no double blank lines or leading line spaces survive");
        // Verify idempotence
        MidiFixer.Result second = MidiFixer.fixBytes(prev.baseAfterBytes, new MidiFixer.Options());
        assertEquals(0, second.totalFixes(), "idempotent after fix");
        passed++;
    }

    private static void testSpacedChordsAndCrossEventCollapse() throws Exception {
        // Real .kar pattern (M-Live / Italian karaoke): FF 01 chords with spaces like "B m", "B m7",
        // "C (9)", "D /F#", "F# aug", "A " interleaved between consecutive FF 05 0D events
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Riga1".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "B m".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "B m7".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "C (9)".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Riga2".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "D /F#".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "F# aug".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "A ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Riga3".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        assertEquals(6, prev.hiddenChordCount, "all 6 spaced/single FF 01 chords detected");
        assertEquals("Riga1\nRiga2\nRiga3", prev.afterText, "consecutive 0D across spaced chords collapsed");
        MidiFixer.Result second = MidiFixer.fixBytes(prev.baseAfterBytes, new MidiFixer.Options());
        assertEquals(0, second.totalFixes(), "idempotent after spaced-chord collapse");
        passed++;
    }

    private static void testAutoConvertFormat1ToFormat0() throws Exception {
        byte[] track0 = buildTrack(
                metaEvent(0, 0x03, "SongTitle".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x51, new byte[]{0x07, (byte) 0xA1, 0x20}), // 120 BPM
                endOfTrack(200)
        );
        byte[] track1 = buildTrack(
                metaEvent(0, 0x03, "Chords".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x01, "C".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(30, 0x05, "Ciao\r".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        );
        byte[] track2 = buildTrack(
                metaEvent(0, 0x03, "Melody".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(10, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(30, new byte[]{60, 0}), // running status Note On vel 0 at tick 40
                metaEvent(20, 0x05, "\rMondo".getBytes(StandardCharsets.ISO_8859_1)), // tick 60
                endOfTrack(40)
        );
        byte[] smfFmt1 = buildSmf(track0, track1, track2);
        // Append a Yamaha CASM chunk to ensure non-MTrk chunks survive Format 0 conversion
        ByteArrayOutputStream withCasm = new ByteArrayOutputStream();
        withCasm.write(smfFmt1);
        withCasm.write(new byte[]{'C', 'A', 'S', 'M', 0, 0, 0, 4, 1, 2, 3, 4});
        byte[] input = withCasm.toByteArray();

        MidiFixer.Result res = MidiFixer.fixBytes(input, new MidiFixer.Options());
        assertTrue(res.validMidi && res.modified(), "Format 1 file modified");
        assertTrue(res.convertedToFormat0, "convertedToFormat0 flag set");
        assertEquals(0, ((res.outputBytes[8] & 0xFF) << 8) | (res.outputBytes[9] & 0xFF), "header format is 0");
        assertEquals(1, ((res.outputBytes[10] & 0xFF) << 8) | (res.outputBytes[11] & 0xFF), "header ntrks is 1");

        // Verify CASM chunk preserved at the end
        int len = res.outputBytes.length;
        assertEquals((int) 'C', res.outputBytes[len - 12] & 0xFF, "CASM preserved");
        assertEquals(4, res.outputBytes[len - 1] & 0xFF, "CASM payload preserved");

        // Verify javax.sound.midi parses the Format 0 output cleanly with 1 track and exact ticks
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(res.outputBytes));
        assertEquals(1, seq.getTracks().length, "single merged track");
        assertEquals(200L, seq.getTickLength(), "max track tick preserved");

        // Verify cross-track duplicate 0D collapsed after merging to Format 0
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(res.outputBytes, new MidiFixer.Options());
        assertEquals("Ciao\nMondo", prev.afterText, "cross-track 0D collapsed in Format 0");

        // Verify idempotency on second pass
        MidiFixer.Result second = MidiFixer.fixBytes(res.outputBytes, new MidiFixer.Options());
        assertTrue(!second.convertedToFormat0 && !second.modified() && second.totalFixes() == 0,
                "Format 0 output is idempotent");
        passed++;
    }

    private static void testFormat0PreservesMidiPortAndSkipsTruncatedMerge() throws Exception {
        // 1. Interleaved MIDI Port (FF 21 01) routing across two tracks
        byte[] tPort0 = buildTrack(
                metaEvent(0, 0x21, new byte[]{0x00}),
                rawEvent(10, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(30, new byte[]{(byte) 0x80, 60, 0}), // tick 40
                endOfTrack(0)
        );
        byte[] tPort1 = buildTrack(
                metaEvent(0, 0x21, new byte[]{0x01}),
                rawEvent(20, new byte[]{(byte) 0x90, 64, 100}), // tick 20
                endOfTrack(0)
        );
        MidiFixer.Result portRes = MidiFixer.fixBytes(buildSmf(tPort0, tPort1), new MidiFixer.Options());
        assertTrue(portRes.convertedToFormat0 && portRes.modified(), "port test converted to Format 0");
        Sequence portSeq = MidiSystem.getSequence(new ByteArrayInputStream(portRes.outputBytes));
        Track merged = portSeq.getTracks()[0];
        // Expect port switches: port 0 before tick 10, port 1 before tick 20, port 0 restored before tick 40
        int activePort = -1;
        int notesChecked = 0;
        for (int i = 0; i < merged.size(); i++) {
            MidiEvent ev = merged.get(i);
            if (ev.getMessage() instanceof MetaMessage) {
                MetaMessage mm = (MetaMessage) ev.getMessage();
                if (mm.getType() == 0x21 && mm.getData().length == 1) {
                    activePort = mm.getData()[0] & 0xFF;
                }
            } else if (ev.getMessage() instanceof ShortMessage) {
                ShortMessage sm = (ShortMessage) ev.getMessage();
                if (sm.getData1() == 60) {
                    assertEquals(0, activePort, "note 60 stays on port 0");
                    notesChecked++;
                } else if (sm.getData1() == 64) {
                    assertEquals(1, activePort, "note 64 stays on port 1");
                    notesChecked++;
                }
            }
        }
        assertEquals(3, notesChecked, "all 3 notes checked with correct MIDI port");

        // 2. Truncated/unparseable track must NOT be silently dropped by Format 0 merge
        byte[] goodTrack = buildTrack(
                metaEvent(0, 0x05, "Ciao\r\nMondo".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        );
        byte[] brokenTrack = new byte[]{0x00, (byte) 0x90, 60}; // truncated Note On (missing velocity byte)
        MidiFixer.Result truncRes = MidiFixer.fixBytes(buildSmf(goodTrack, brokenTrack), new MidiFixer.Options());
        assertTrue(truncRes.validMidi && !truncRes.convertedToFormat0, "skips Format 0 merge on truncated track");
        assertEquals(1, truncRes.lyricFixes, "still fixes valid track");
        // Broken track's raw bytes preserved verbatim
        int tl = truncRes.outputBytes.length;
        assertEquals((int) 0x90, truncRes.outputBytes[tl - 2] & 0xFF, "truncated track byte preserved");
        assertEquals(60, truncRes.outputBytes[tl - 1] & 0xFF, "truncated track tail preserved");
        passed++;
    }

    private static void testStripAllRightsReservedFirstLine() throws Exception {
        // 1. Split across multiple Lyric events (exact Bersani - Cattiva.kar pattern)
        byte[] splitSmf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "All ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "rights".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, " re".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "served ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(400, 0x05, "\"Cattiva\"".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData splitPrev = MidiFixer.buildPreview(splitSmf, new MidiFixer.Options());
        assertEquals("\"Cattiva\"", splitPrev.afterText, "multi-event All rights reserved stripped");
        assertTrue(splitPrev.fixResult.modified() && splitPrev.fixResult.totalFixes() > 0, "marked modified");
        // Verify timing preserved: "Cattiva" stays at tick 400
        assertEquals(400L, splitPrev.afterEvents.get(0).tick, "delta timing preserved after stripping first line");

        // 2. Singular "All right reserved" inline in single event
        byte[] inlineSmf = buildSmf(buildTrack(
                metaEvent(10, 0x05, "ALL RIGHT RESERVED.\r\nPrima riga".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData inlinePrev = MidiFixer.buildPreview(inlineSmf, new MidiFixer.Options());
        assertEquals("Prima riga", inlinePrev.afterText, "inline All right reserved stripped");

        // 3. On second / middle line (without quotes) -> stripped without blank lines
        byte[] middleLineSmf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Titolo\rAll right reserved\rRiga 2".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData middlePrev = MidiFixer.buildPreview(middleLineSmf, new MidiFixer.Options());
        assertEquals("Titolo\nRiga 2", middlePrev.afterText, "middle-line All right reserved stripped");

        // 4. Multi-event on a later line + final line without trailing newline
        byte[] multiLaterSmf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Prima riga\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "All ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "right ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "reserved\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Seconda riga\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "All rights reserved".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData multiLaterPrev = MidiFixer.buildPreview(multiLaterSmf, new MidiFixer.Options());
        assertEquals("Prima riga\nSeconda riga\n", multiLaterPrev.afterText, "later multi-event and trailing lines stripped");

        // 5. Accented letters around notice -> must NOT be stripped
        byte[] accentedSmf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "\u00c8 All rights reserved\rRiga 2".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData accentedPrev = MidiFixer.buildPreview(accentedSmf, new MidiFixer.Options());
        assertEquals("\u00c8 All rights reserved\nRiga 2", accentedPrev.afterText, "accented line kept");

        // 6. When FF 01 and FF 05 coexist, FF 05 wins by priority: FF 01 is removed and "All rights reserved" is stripped
        byte[] mixedNoticeSmf = buildSmf(buildTrack(
                metaEvent(0, 0x01, "Copyright 2026 - ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(5, 0x05, "All rights reserved\rRiga 2".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData mixedPrev = MidiFixer.buildPreview(mixedNoticeSmf, new MidiFixer.Options());
        assertEquals("Riga 2", mixedPrev.afterText, "FF 01 removed by priority and All rights reserved stripped");

        // 7. WORDBOX preceded by Soft Karaoke @K/@T/@L headers must still strip "ALL RIGHTS RESERVED"
        byte[] wbWithKarHeadersSmf = buildSmf(buildTrack(
                metaEvent(0, 0x01, "@KMIDI KARAOKE FILE".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "@TLyrics".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "@LENGL".getBytes(StandardCharsets.ISO_8859_1)),
                wordBoxSysEx(0, 0x04, "ALL RIGHTS RESERVED \r"),
                wordBoxSysEx(0, 0x05, "COL TEMPO\r"),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 0}),
                wordBoxSysEx(0, 0x08, ""),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 4}),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 10}),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 20}),
                rawEvent(480, new byte[]{(byte) 0xB0, 0x1F, 0}),
                wordBoxSysEx(0, 0x08, ""),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 4}),
                rawEvent(120, new byte[]{(byte) 0xB0, 0x1F, 9}),
                endOfTrack(100)
        ));
        MidiFixer.PreviewData wbKarPrev = MidiFixer.buildPreview(wbWithKarHeadersSmf, new MidiFixer.Options());
        assertEquals("COL TEMPO\n", wbKarPrev.afterText, "WORDBOX after @K/@T/@L headers strips ALL RIGHTS RESERVED");
        assertTrue(wbKarPrev.fixResult.modified(), "WORDBOX with ALL RIGHTS RESERVED marked modified");
        assertEquals(480L, wbKarPrev.afterEvents.get(0).tick, "WORDBOX first kept syllable tick preserved");

        // 8. Soft Karaoke FF 01 preceded by @K/@T/@L headers must still strip "All rights reserved"
        byte[] karTextSmf = buildSmf(buildTrack(
                metaEvent(0, 0x01, "@KMIDI KARAOKE FILE".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "@TLyrics".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "@LENGL".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "All rights reserved\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x01, "Prima riga".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData karTextPrev = MidiFixer.buildPreview(karTextSmf, new MidiFixer.Options());
        assertTrue(!karTextPrev.afterText.toLowerCase(Locale.ROOT).contains("rights reserved"),
                "Soft Karaoke FF 01 after @K/@T/@L headers strips All rights reserved");
        assertTrue(karTextPrev.afterText.contains("Prima riga"), "Soft Karaoke lyric kept after stripping");
        passed++;
    }

    private static void testStripLeadingSpacesAtLineStarts() throws Exception {
        // 1. Multi-event and intra-event leading spaces at start of lines stripped; mid-line spaces kept
        byte[] smf = buildSmf(buildTrack(
                metaEvent(100, 0x05, "   Prima ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, " riga\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, " ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "  Seconda\r   Terza ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, " parola".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        assertEquals("Prima  riga\nSeconda\nTerza  parola", prev.afterText,
                "leading spaces stripped at every line start while mid-line spaces preserved");
        assertEquals(100L, prev.afterEvents.get(0).tick, "first event tick preserved");
        assertEquals(300L, prev.afterEvents.get(2).tick, "delta folded across removed space-only event");

        // 2. Idempotence check
        MidiFixer.Result second = MidiFixer.fixBytes(prev.baseAfterBytes, new MidiFixer.Options());
        assertEquals(0, second.totalFixes(), "idempotent after stripping leading line spaces");

        // 3. WORDBOX line with leading space (e.g. " KAR VERSION BY AGIAMBRO\r")
        byte[] wbSmf = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "  PRIMA RIGA\r"),
                wordBoxSysEx(0, 0x05, " KAR VERSION\r"),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 0}),
                wordBoxSysEx(0, 0x08, ""),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 12}),
                rawEvent(480, new byte[]{(byte) 0xB0, 0x1F, 0}),
                wordBoxSysEx(0, 0x08, ""),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 5}),
                rawEvent(120, new byte[]{(byte) 0xB0, 0x1F, 12}),
                endOfTrack(100)
        ));
        MidiFixer.PreviewData wbPrev = MidiFixer.buildPreview(wbSmf, new MidiFixer.Options());
        assertEquals("PRIMA RIGA\nKAR VERSION\n", wbPrev.afterText, "WORDBOX leading line spaces stripped");
        passed++;
    }

    private static void testExtractMidiNotesAndSyllableRetiming() throws Exception {
        // Melody on Ch 4 (status 0x93) with running status, plus two mismatched syllables
        byte[] smf = buildSmf(buildTrack(
                metaEvent(90, 0x05, "Ci".getBytes(StandardCharsets.ISO_8859_1)),      // tick 90 (eventIndex 0)
                rawEvent(30, new byte[]{(byte) 0x93, 60, 100}),                     // tick 120 C4 On
                metaEvent(80, 0x05, "ao".getBytes(StandardCharsets.ISO_8859_1)),    // tick 200 (eventIndex 2)
                rawEvent(40, new byte[]{(byte) 0x93, 60, 0}),                       // tick 240 C4 Off
                rawEvent(0, new byte[]{64, 100}),                                   // tick 240 E4 On (running status!)
                rawEvent(120, new byte[]{64, 0}),                                   // tick 360 E4 Off (running status!)
                rawEvent(0, new byte[]{67, 100}),                                   // tick 360 G4 On (running status!)
                rawEvent(120, new byte[]{67, 0}),                                   // tick 480 G4 Off (running status!)
                endOfTrack(0)
        ));

        MidiFixer.MidiTimingInfo info = MidiFixer.extractMidiNotes(smf);
        assertEquals(120, info.ppqn, "ppqn extracted");
        assertEquals(3, info.channelNoteCounts[3], "3 notes on channel 4 (index 3)");
        assertEquals(3, info.notes.size(), "total 3 notes");
        assertEquals(60, info.notes.get(0).pitch, "first note C4");
        assertEquals(120L, info.notes.get(0).startTick, "C4 start tick");
        assertEquals(240L, info.notes.get(0).endTick, "C4 end tick");
        assertEquals(360L, info.notes.get(2).startTick, "G4 start tick");

        // Snap "Ci" (event 0) -> 120 (C4) and "ao" (event 2) -> 360 (G4, crossing running-status notes!)
        java.util.List<MidiFixer.SyllableMove> moves = new java.util.ArrayList<MidiFixer.SyllableMove>();
        moves.add(new MidiFixer.SyllableMove(0, 0, 120L, null));
        moves.add(new MidiFixer.SyllableMove(0, 2, 360L, null));
        byte[] retimed = MidiFixer.applySyllableRetiming(smf, moves);

        // Verify valid MIDI + exact note ticks + exact new syllable ticks
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(retimed));
        assertEquals(1, seq.getTracks().length, "single track");
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(retimed, new MidiFixer.Options());
        assertEquals(2, prev.afterEvents.size(), "2 syllable events preserved");
        assertEquals(120L, prev.afterEvents.get(0).tick, "Ci snapped to C4 tick 120");
        assertEquals(360L, prev.afterEvents.get(1).tick, "ao snapped to G4 tick 360");
        MidiFixer.MidiTimingInfo afterInfo = MidiFixer.extractMidiNotes(retimed);
        assertEquals(3, afterInfo.notes.size(), "all 3 notes intact after retiming across running status");
        assertEquals(240L, afterInfo.notes.get(1).startTick, "E4 start tick intact");
        assertEquals(360L, afterInfo.notes.get(2).startTick, "G4 start tick intact");
        passed++;
    }

    private static void testAutoInsertNewlinesByLengthAndTimeGap() throws Exception {
        // 1. Time gap using Set Tempo (120 BPM = 500000 us/quarter, PPQN = 120 -> 120 ticks = 500 ms)
        byte[] tempo120 = new byte[]{0x07, (byte) 0xA1, 0x20};
        byte[] gapSmf = buildSmf(buildTrack(
                metaEvent(0, 0x51, tempo120),
                metaEvent(0, 0x05, "Ciao ".getBytes(StandardCharsets.ISO_8859_1)),     // 0 ms
                metaEvent(60, 0x05, "mon".getBytes(StandardCharsets.ISO_8859_1)),      // 250 ms
                metaEvent(60, 0x05, "do".getBytes(StandardCharsets.ISO_8859_1)),       // 500 ms
                metaEvent(360, 0x05, " Nuova ".getBytes(StandardCharsets.ISO_8859_1)), // 2000 ms (gap = 1500 ms)
                metaEvent(60, 0x05, "riga".getBytes(StandardCharsets.ISO_8859_1)),     // 2250 ms
                endOfTrack(10)
        ));
        // Default options: disabled
        MidiFixer.PreviewData offPrev = MidiFixer.buildPreview(gapSmf, new MidiFixer.Options());
        assertEquals("Ciao mondo Nuova riga", offPrev.afterText, "auto-newline off by default");

        MidiFixer.Options optGap = new MidiFixer.Options();
        optGap.autoInsertNewlines = true;
        optGap.autoNewlineMaxChars = 36;
        optGap.autoNewlineGapMs = 1000;
        MidiFixer.PreviewData gapPrev = MidiFixer.buildPreview(gapSmf, optGap);
        assertEquals("Ciao mondo\nNuova riga", gapPrev.afterText, "auto-newline inserted on 1500ms gap");
        // Idempotent second pass
        MidiFixer.Result gapPass2 = MidiFixer.fixBytes(gapPrev.baseAfterBytes, optGap);
        assertTrue(!gapPass2.modified() && gapPass2.totalFixes() == 0, "auto-newline idempotent");

        // 2. Word-boundary aware line length across split syllables
        byte[] lenSmf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Una ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "not".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "te ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "bel".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "lis".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "si".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "ma ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "qui".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options optLen = new MidiFixer.Options();
        optLen.autoInsertNewlines = true;
        optLen.autoNewlineMaxChars = 16;
        optLen.autoNewlineGapMs = 5000;
        MidiFixer.PreviewData lenPrev = MidiFixer.buildPreview(lenSmf, optLen);
        assertEquals("Una notte \nbellissima qui", lenPrev.afterText, "breaks at word boundary before 'bellissima'");

        // 3. Single long event without any newline
        byte[] singleSmf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Questa frase lunga senza ritorno a capo".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options optSingle = new MidiFixer.Options();
        optSingle.autoInsertNewlines = true;
        optSingle.autoNewlineMaxChars = 18;
        optSingle.autoNewlineGapMs = 5000;
        MidiFixer.PreviewData singlePrev = MidiFixer.buildPreview(singleSmf, optSingle);
        String[] lines = singlePrev.afterText.split("\n", -1);
        assertTrue(lines.length >= 3, "single long event wrapped into multiple lines");
        for (int i = 0; i < lines.length; i++) {
            assertTrue(lines[i].length() <= 18, "wrapped line <= maxChars: " + lines[i]);
        }
        MidiFixer.Result singlePass2 = MidiFixer.fixBytes(singlePrev.baseAfterBytes, optSingle);
        assertTrue(!singlePass2.modified() && singlePass2.totalFixes() == 0, "single event wrap idempotent");
        passed++;
    }

    // --- Helpers ---

    private static byte[] buildSmf(byte[]... tracks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('M'); out.write('T'); out.write('h'); out.write('d');
        writeBE32(out, 6);
        out.write(0); out.write(tracks.length > 1 ? 1 : 0); // format
        out.write((tracks.length >> 8) & 0xFF); out.write(tracks.length & 0xFF);
        out.write(0); out.write(120); // 120 ppqn
        for (byte[] tr : tracks) {
            out.write('M'); out.write('T'); out.write('r'); out.write('k');
            writeBE32(out, tr.length);
            out.write(tr, 0, tr.length);
        }
        return out.toByteArray();
    }

    private static byte[] buildTrack(byte[]... events) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] ev : events) {
            out.write(ev, 0, ev.length);
        }
        return out.toByteArray();
    }

    private static byte[] metaEvent(long delta, int type, byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVlq(out, delta);
        out.write(0xFF);
        out.write(type);
        writeVlq(out, data.length);
        out.write(data, 0, data.length);
        return out.toByteArray();
    }

    private static void testImportExportLyricsAndReplaceSyllables() throws Exception {
        // 1. Export with '|' separator and exact round-trip via parseImportedLyrics
        java.util.List<String> origSyllables = Arrays.asList("Ci", "ao ", "\nmon", "do");
        String withPipe = SyllableNoteEditorDialog.formatLyricsForExport(origSyllables, true);
        assertEquals("Ci|ao \nmon|do", withPipe, "Export with pipe separator");
        java.util.List<String> parsedPipe = SyllableNoteEditorDialog.parseImportedLyrics(withPipe);
        assertEquals(origSyllables, parsedPipe, "Round-trip pipe lyrics should match exactly");

        // 1b. Single multi-word syllable per line and literal '|' round-trip
        java.util.List<String> singlePerLine = Arrays.asList("Prima riga", "\nSeconda riga");
        String singlePipe = SyllableNoteEditorDialog.formatLyricsForExport(singlePerLine, true);
        assertEquals(singlePerLine, SyllableNoteEditorDialog.parseImportedLyrics(singlePipe),
                "Single-syllable-per-line delimited export should round-trip without splitting words");
        java.util.List<String> literalPipe = Arrays.asList("A|B", "C\\", "D");
        String escPipe = SyllableNoteEditorDialog.formatLyricsForExport(literalPipe, true);
        assertEquals(literalPipe, SyllableNoteEditorDialog.parseImportedLyrics(escPipe),
                "Literal pipe and trailing backslash should round-trip cleanly");

        // 1c. Karaoke metadata header detection
        MidiFixer.PreviewEvent karHeader = new MidiFixer.PreviewEvent(
                0, 0, 0, 0, MidiFixer.META_TEXT, false, "@KMIDI KARAOKE FILE".getBytes(StandardCharsets.ISO_8859_1));
        MidiFixer.PreviewEvent normalLyric = new MidiFixer.PreviewEvent(
                0, 0, 1, 1, MidiFixer.META_LYRIC, false, "Ciao".getBytes(StandardCharsets.ISO_8859_1));
        assertTrue(SyllableNoteEditorDialog.isKaraokeMetadata(karHeader), "Karaoke @K header detected as metadata");
        assertTrue(!SyllableNoteEditorDialog.isKaraokeMetadata(normalLyric), "Normal lyric not metadata");

        // 2. Plain text export and import (word-per-syllable with newline prefix on line 2+)
        String plain = SyllableNoteEditorDialog.formatLyricsForExport(origSyllables, false);
        assertEquals("Ciao \nmondo", plain, "Plain text export");
        java.util.List<String> parsedPlain = SyllableNoteEditorDialog.parseImportedLyrics("Prima riga\nSeconda riga");
        assertEquals(Arrays.asList("Prima ", "riga", "\nSeconda ", "riga"), parsedPlain,
                "Plain text import splits words and preserves line breaks");

        // 3. Replace existing lyrics with different syllable count while preserving notes & chords
        byte[] track = buildTrack(
                rawEvent(0, new byte[]{(byte) 0x90, 60, 100}),
                metaEvent(0, 0x01, "Cm7".getBytes(StandardCharsets.ISO_8859_1)), // chord (must survive)
                metaEvent(0, 0x05, "Vec".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(480, new byte[]{(byte) 0x80, 60, 0}),
                rawEvent(0, new byte[]{(byte) 0x90, 64, 100}),
                metaEvent(0, 0x05, "chia".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(480, new byte[]{(byte) 0x80, 64, 0}),
                rawEvent(0, new byte[]{(byte) 0x90, 67, 100}),
                rawEvent(480, new byte[]{(byte) 0x80, 67, 0}),
                endOfTrack(0)
        );
        byte[] smf = buildSmf(track);
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        java.util.Set<Long> removeKeys = new java.util.LinkedHashSet<Long>();
        for (MidiFixer.PreviewEvent ev : prev.beforeEvents) {
            if (!ev.chord) {
                removeKeys.add(Long.valueOf((((long) ev.trackIndex) << 32) | (ev.eventIndex & 0xFFFFFFFFL)));
            }
        }
        assertEquals(2, removeKeys.size(), "Two non-chord lyrics to remove");

        java.util.List<MidiFixer.SyllableSpec> newSpecs = Arrays.asList(
                new MidiFixer.SyllableSpec(0, MidiFixer.META_LYRIC, MidiFixer.encodeEditedText("Nuo")),
                new MidiFixer.SyllableSpec(480, MidiFixer.META_LYRIC, MidiFixer.encodeEditedText("va ")),
                new MidiFixer.SyllableSpec(960, MidiFixer.META_LYRIC, MidiFixer.encodeEditedText("\nfra")),
                new MidiFixer.SyllableSpec(1440, MidiFixer.META_LYRIC, MidiFixer.encodeEditedText("se"))
        );
        byte[] replaced = MidiFixer.replaceSyllables(smf, removeKeys, 0, newSpecs);

        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(replaced));
        MidiFixer.MidiTimingInfo notesInfo = MidiFixer.extractMidiNotes(replaced);
        assertEquals(3, notesInfo.notes.size(), "All 3 MIDI notes must be preserved");
        MidiFixer.PreviewData afterPrev = MidiFixer.buildPreview(replaced, new MidiFixer.Options());
        int chordCount = 0;
        java.util.List<String> newLyricTexts = new java.util.ArrayList<String>();
        for (MidiFixer.PreviewEvent ev : afterPrev.beforeEvents) {
            if (ev.chord) {
                chordCount++;
            } else {
                newLyricTexts.add(MidiFixer.renderEventPayload(ev.payload, false));
            }
        }
        assertEquals(1, chordCount, "Chord event must be preserved");
        assertEquals(Arrays.asList("Nuo", "va ", "\nfra", "se"), newLyricTexts,
                "Replaced lyrics should match imported specs");
        assertTrue(seq.getTracks()[0].size() > 0, "Replaced SMF must remain valid");

        // 4. Insert lyrics into a MIDI file with zero existing lyrics
        byte[] noLyricsTrack = buildTrack(
                rawEvent(0, new byte[]{(byte) 0x90, 62, 100}),
                rawEvent(480, new byte[]{(byte) 0x80, 62, 0}),
                endOfTrack(0)
        );
        byte[] noLyricsSmf = buildSmf(noLyricsTrack);
        byte[] inserted = MidiFixer.replaceSyllables(
                noLyricsSmf,
                java.util.Collections.<Long>emptySet(),
                0,
                Arrays.asList(new MidiFixer.SyllableSpec(0, MidiFixer.META_LYRIC, MidiFixer.encodeEditedText("Solo")))
        );
        MidiFixer.PreviewData insPrev = MidiFixer.buildPreview(inserted, new MidiFixer.Options());
        assertEquals(1, insPrev.beforeEvents.size(), "Inserted lyric event present in MIDI without original lyrics");
        assertEquals("Solo", MidiFixer.renderEventPayload(insPrev.beforeEvents.get(0).payload, false),
                "Inserted lyric text matches");
        assertEquals(1, MidiFixer.extractMidiNotes(inserted).notes.size(), "Original note preserved");
        passed++;
    }

    private static byte[] rawEvent(long delta, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVlq(out, delta);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static byte[] endOfTrack(long delta) {
        return metaEvent(delta, 0x2F, new byte[0]);
    }

    private static String metaText(MidiEvent ev) {
        MetaMessage mm = (MetaMessage) ev.getMessage();
        return new String(mm.getData(), StandardCharsets.ISO_8859_1);
    }

    private static void testWordBoxPriorityAndOutputFormats() throws Exception {
        // 1. Valid WORDBOX + Lyrics + Text + Chord + Soft Karaoke metadata + Note:
        //    AUTO must pick WORDBOX, remove Lyrics and non-chord Text, and preserve chords/metadata/notes.
        byte[] allThree = buildSmf(buildTrack(
                metaEvent(0, 0x01, "@KMIDI KARAOKE FILE".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "[Am7]".getBytes(StandardCharsets.ISO_8859_1)),
                wordBoxSysEx(0, 0x04, "WordBox riga 1\r\n"),
                rawEvent(10, new byte[]{(byte) 0x90, 60, 100}),
                metaEvent(0, 0x05, "Lyrics vecchi".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "Text vecchi".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(60, new byte[]{60, 0}), // running status Note Off across removed Meta events
                wordBoxSysEx(60, 0x05, "WordBox riga 2\n"),
                endOfTrack(10)
        ));

        MidiFixer.Options autoToLyric = new MidiFixer.Options();
        autoToLyric.inputSource = MidiFixer.InputLyricSource.AUTO;
        autoToLyric.outputFormat = MidiFixer.OutputLyricFormat.LYRIC;
        MidiFixer.PreviewData prevWb = MidiFixer.buildPreview(allThree, autoToLyric);
        assertEquals(MidiFixer.InputLyricSource.WORDBOX, prevWb.detectedSource, "AUTO detects WORDBOX");
        assertTrue(!prevWb.wordBoxOnlyQuestionMarks, "valid WORDBOX is not question-marks-only");
        assertTrue(prevWb.afterText.contains("WordBox riga 1") && prevWb.afterText.contains("WordBox riga 2"),
                "WORDBOX lyrics converted");
        assertTrue(!prevWb.afterText.contains("Lyrics vecchi") && !prevWb.afterText.contains("Text vecchi"),
                "alternative formats removed");

        MidiFixer.Result resWbToLyric = MidiFixer.fixBytes(allThree, autoToLyric);
        assertTrue(resWbToLyric.validMidi && resWbToLyric.modified(), "WORDBOX->LYRIC modified valid SMF");
        Sequence seqWb = MidiSystem.getSequence(new ByteArrayInputStream(resWbToLyric.outputBytes));
        Track trWb = seqWb.getTracks()[0];
        boolean foundMeta = false, foundChord = false, foundWbSysEx = false, foundOldLyric = false, foundOldText = false;
        int noteCount = 0;
        for (int i = 0; i < trWb.size(); i++) {
            MidiMessage m = trWb.get(i).getMessage();
            if (m instanceof MetaMessage) {
                MetaMessage mm = (MetaMessage) m;
                String s = new String(mm.getData(), StandardCharsets.ISO_8859_1);
                if (mm.getType() == 0x01 && s.equals("@KMIDI KARAOKE FILE")) foundMeta = true;
                if (mm.getType() == 0x01 && s.equals("[Am7]")) foundChord = true;
                if (mm.getType() == 0x05 && s.contains("Lyrics vecchi")) foundOldLyric = true;
                if (mm.getType() == 0x01 && s.contains("Text vecchi")) foundOldText = true;
            } else if (m instanceof SysexMessage) {
                byte[] d = ((SysexMessage) m).getData();
                if (MidiFixer.isWordBoxLyricSysEx(d, 0, d.length)) foundWbSysEx = true;
            } else if (m instanceof ShortMessage) {
                int cmd = ((ShortMessage) m).getCommand();
                if (cmd == ShortMessage.NOTE_ON || cmd == ShortMessage.NOTE_OFF) noteCount++;
            }
        }
        assertTrue(foundMeta, "@K metadata preserved");
        assertTrue(foundChord, "chord preserved");
        assertTrue(!foundWbSysEx, "WORDBOX SysEx removed after conversion to LYRIC");
        assertTrue(!foundOldLyric && !foundOldText, "old Lyric/Text removed");
        assertEquals(2, noteCount, "note on/off preserved with running status");

        // 2. WORDBOX containing only '?' + Lyrics + Text -> AUTO ignores WORDBOX and picks Lyrics
        byte[] qMarkWbWithLyrics = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "????  ???\n"),
                wordBoxSysEx(60, 0x05, "   ???   \n"),
                metaEvent(0, 0x05, "Vero testo\r\nSeconda riga".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "Testo scartato".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.PreviewData prevQ = MidiFixer.buildPreview(qMarkWbWithLyrics, new MidiFixer.Options());
        assertEquals(MidiFixer.InputLyricSource.LYRIC, prevQ.detectedSource, "?-only WORDBOX falls back to LYRIC");
        assertTrue(prevQ.wordBoxOnlyQuestionMarks, "wordBoxOnlyQuestionMarks flag set");
        assertEquals("Vero testo\nSeconda riga", prevQ.afterText, "Lyrics cleaned and Text dropped");

        // 3. WORDBOX containing only '?' alone -> detectedSource == null, wordBoxOnlyQuestionMarks == true
        byte[] qMarkOnly = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "?????\n"),
                wordBoxSysEx(60, 0x05, "??  ??\r\n"),
                endOfTrack(0)
        ));
        MidiFixer.PreviewData prevQOnly = MidiFixer.buildPreview(qMarkOnly, new MidiFixer.Options());
        assertEquals(null, prevQOnly.detectedSource, "?-only WORDBOX alone has null source");
        assertTrue(prevQOnly.wordBoxOnlyQuestionMarks, "?-only flag set");
        assertTrue(!MidiFixer.fixBytes(qMarkOnly, new MidiFixer.Options()).modified(), "?-only file untouched");

        // 4. Explicit inputSource = TEXT + outputFormat = WORDBOX -> converts Text to WORDBOX and drops Lyrics
        MidiFixer.Options textToWb = new MidiFixer.Options();
        textToWb.inputSource = MidiFixer.InputLyricSource.TEXT;
        textToWb.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
        MidiFixer.Result resTextToWb = MidiFixer.fixBytes(allThree, textToWb);
        assertTrue(resTextToWb.validMidi && resTextToWb.modified(), "TEXT->WORDBOX valid");
        MidiFixer.PreviewData roundTripPrev = MidiFixer.buildPreview(resTextToWb.outputBytes, new MidiFixer.Options());
        assertEquals(MidiFixer.InputLyricSource.WORDBOX, roundTripPrev.detectedSource, "output detected as WORDBOX");
        assertTrue(roundTripPrev.afterText.contains("Text vecchi"), "selected TEXT converted to WORDBOX");
        assertTrue(!roundTripPrev.afterText.contains("WordBox riga 1") && !roundTripPrev.afterText.contains("Lyrics vecchi"),
                "other formats eliminated");

        // 5. Standalone 0D events must be preserved when converting to WORDBOX (both in preview and round-trip)
        byte[] withStandaloneCr = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Prima".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "Seconda".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "\r\n".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "Terza".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options lyricToWb = new MidiFixer.Options();
        lyricToWb.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
        MidiFixer.PreviewData wbCrPrev = MidiFixer.buildPreview(withStandaloneCr, lyricToWb);
        assertEquals("Prima\nSeconda\nTerza", wbCrPrev.afterText, "WORDBOX output preview preserves standalone 0D");
        MidiFixer.Result wbCrRes = MidiFixer.fixBytes(withStandaloneCr, lyricToWb);
        MidiFixer.PreviewData wbReloadPrev = MidiFixer.buildPreview(wbCrRes.outputBytes, new MidiFixer.Options());
        assertEquals(MidiFixer.InputLyricSource.WORDBOX, wbReloadPrev.detectedSource, "reloaded as WORDBOX");
        assertEquals("Prima\nSeconda\nTerza", wbReloadPrev.afterText, "reloaded WORDBOX preserves standalone 0D");

        // 6. CLI -input-format and -output-format flags
        Path tmpDir = Files.createTempDirectory("mnf-wb-cli-");
        try {
            Path inFile = tmpDir.resolve("mixed.mid");
            Path outDir = tmpDir.resolve("out");
            Files.write(inFile, allThree);
            int rc = CommandLine.run(new String[]{
                    "-input-format", "text",
                    "-output-format", "lyric",
                    "-out", outDir.toString(),
                    inFile.toString()
            });
            assertEquals(0, rc, "CLI -input-format/-output-format exit code");
            byte[] cliOut = Files.readAllBytes(outDir.resolve("mixed.mid"));
            MidiFixer.PreviewData cliPrev = MidiFixer.buildPreview(cliOut, new MidiFixer.Options());
            assertEquals(MidiFixer.InputLyricSource.LYRIC, cliPrev.detectedSource, "CLI output is LYRIC");
            assertEquals("Text vecchi", cliPrev.afterText, "CLI converted TEXT to LYRIC");
        } finally {
            deleteTree(tmpDir);
        }
        passed++;
    }

    private static void testUppercaseOutputOption() throws Exception {
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x01, "@KMIDI KARAOKE FILE".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "@TLa vita e' bella".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "[Am7]".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Perch\u00e9 \u00e8 cos\u00ec".getBytes("Windows-1252")),
                metaEvent(20, 0x05, "\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(20, 0x05, "pi\u00f9 bella".getBytes("Windows-1252")),
                endOfTrack(10)
        ));

        // Lyrics uppercase + WORDBOX uppercase (preserves standalone 0D, chords, and @T metadata)
        MidiFixer.Options optWb = new MidiFixer.Options();
        optWb.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
        optWb.uppercaseOutput = true;
        MidiFixer.Result resWb = MidiFixer.fixBytes(smf, optWb);
        assertTrue(resWb.validMidi && resWb.modified(), "uppercase WORDBOX modified");
        MidiFixer.PreviewData prevWb = MidiFixer.buildPreview(resWb.outputBytes, new MidiFixer.Options());
        assertEquals(MidiFixer.InputLyricSource.WORDBOX, prevWb.detectedSource, "uppercase output is WORDBOX");
        assertEquals("PERCH\u00c9 \u00c8 COS\u00cc\nPI\u00d9 BELLA", prevWb.afterText, "Italian accents uppercased and 0D preserved");

        // Chords and Soft Karaoke @T metadata must stay untouched
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(resWb.outputBytes));
        Track tr = seq.getTracks()[0];
        boolean foundMetaExact = false, foundChordExact = false;
        for (int i = 0; i < tr.size(); i++) {
            MidiMessage m = tr.get(i).getMessage();
            if (m instanceof MetaMessage) {
                MetaMessage mm = (MetaMessage) m;
                String s = new String(mm.getData(), StandardCharsets.ISO_8859_1);
                if (mm.getType() == 0x01 && s.equals("@TLa vita e' bella")) foundMetaExact = true;
                if (mm.getType() == 0x01 && s.equals("[Am7]")) foundChordExact = true;
            } else if (m instanceof SysexMessage) {
                byte[] d = ((SysexMessage) m).getData();
                if (d.length >= 6 && d[0] == 0x00 && d[1] == 0x20 && d[2] == 0x24
                        && d[3] == 0x00 && d[4] == 0x01) {
                    int end = (d[d.length - 1] == (byte) 0xF7) ? d.length - 1 : d.length;
                    String s = new String(d, 5, end - 5, StandardCharsets.ISO_8859_1);
                    if (s.equals("Am7")) foundChordExact = true;
                }
            }
        }
        assertTrue(foundMetaExact, "@T metadata case preserved");
        assertTrue(foundChordExact, "chord case preserved");

        // CLI -uppercase flag
        Path tmpDir = Files.createTempDirectory("mnf-upper-cli-");
        try {
            Path inFile = tmpDir.resolve("song.mid");
            Path outDir = tmpDir.resolve("out");
            Files.write(inFile, smf);
            int rc = CommandLine.run(new String[]{"-uppercase", "-out", outDir.toString(), inFile.toString()});
            assertEquals(0, rc, "CLI -uppercase exit code");
            MidiFixer.PreviewData cliPrev = MidiFixer.buildPreview(
                    Files.readAllBytes(outDir.resolve("song.mid")), new MidiFixer.Options());
            assertEquals("PERCH\u00c9 \u00c8 COS\u00cc\nPI\u00d9 BELLA", cliPrev.afterText, "CLI -uppercase output");
        } finally {
            deleteTree(tmpDir);
        }
        passed++;
    }

    private static void testWordBoxQuestionMarkTextFitting() throws Exception {
        // Masked WORDBOX with:
        // - an intro header line (??????? ????) that is NOT in the user's .txt
        // - two lyric lines matching exact lengths + 2:1 merge (l' + amore -> ???????) + note + 08 control SysEx
        byte[] maskedSmf = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "??????? ????\n"),            // 7, 4 (unmatched header)
                rawEvent(10, new byte[]{(byte) 0x90, 60, 100}),
                wordBoxSysEx(20, 0x05, "????? ???? ?? ???\n"),      // 5, 4, 2, 3 -> "Tutta vita cu tte"
                wordBoxSysEx(40, 0x06, "??????? ? ????\n"),         // 7, 1, 4 -> "l'amore e' vero" (2:1 merge!)
                rawEvent(20, new byte[]{(byte) 0x90, 60, 0}),
                endOfTrack(10)
        ));

        assertTrue(MidiFixer.hasQuestionMarkWordBox(maskedSmf), "detects ? WORDBOX");
        MidiFixer.Result maskedRes = MidiFixer.fixBytes(maskedSmf, new MidiFixer.Options());
        assertTrue(maskedRes.validMidi && maskedRes.wordBoxQuestionMarks, "Result flags wordBoxQuestionMarks");
        assertTrue(CommandLine.formatDetails(maskedRes).contains("WORDBOX (?)"), "formatDetails flags WORDBOX (?)");

        // Normal WORDBOX lyrics with '?' punctuation must NOT be flagged as masked
        byte[] punctSmf = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "Dove sei?\n"),
                wordBoxSysEx(20, 0x05, "Dove sei ?\n"),
                wordBoxSysEx(40, 0x06, "Che??\n"),
                endOfTrack(10)
        ));
        assertTrue(!MidiFixer.hasQuestionMarkWordBox(punctSmf), "punctuation '?' not flagged as masked WORDBOX");
        MidiFixer.Result punctRes = MidiFixer.fixBytes(punctSmf, new MidiFixer.Options());
        assertTrue(punctRes.validMidi && !punctRes.wordBoxQuestionMarks, "Result does not flag punctuation '?'");

        String userLyrics = "Tutta vita cu tte\nl' amore e' vero\n";
        MidiFixer.WordBoxFitResult fit = MidiFixer.fitTextIntoWordBox(
                maskedSmf, userLyrics, new MidiFixer.WordBoxFitOptions());
        assertTrue(fit.ok && fit.outputBytes != null, "fit succeeded");
        assertEquals(9, fit.totalSlots, "total ? slots");
        assertTrue(fit.matchedSlots >= 7, "all 7 lyric slots matched (got " + fit.matchedSlots + ")");
        assertTrue(fit.previewText.contains("Tutta vita cu tte"), "line 1 fitted");
        assertTrue(fit.previewText.contains("l'amore"), "2:1 merged word fitted");
        int veroInputPos = userLyrics.indexOf("vero");
        int veroPreviewPos = fit.findPreviewOffsetForInputOffset(veroInputPos);
        assertEquals(fit.previewText.indexOf("vero"), veroPreviewPos,
                "findPreviewOffsetForInputOffset maps edited word to preview offset");

        // Resulting MIDI must be valid SMF with notes intact and now detected as valid WORDBOX
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(fit.outputBytes));
        assertEquals(1, seq.getTracks().length, "valid SMF track");
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(fit.outputBytes, new MidiFixer.Options());
        assertEquals(MidiFixer.InputLyricSource.WORDBOX, prev.detectedSource, "fitted MIDI detected as valid WORDBOX");
        assertTrue(!prev.wordBoxOnlyQuestionMarks, "no longer ?-only");

        // CLI -fit-wordbox + -output-format lyric + -uppercase
        Path tmpDir = Files.createTempDirectory("mnf-wbfit-cli-");
        try {
            Path inMid = tmpDir.resolve("masked.mid");
            Path inTxt = tmpDir.resolve("lyrics.txt");
            Path outDir = tmpDir.resolve("out");
            Files.write(inMid, maskedSmf);
            Files.write(inTxt, userLyrics.getBytes(StandardCharsets.UTF_8));
            int rc = CommandLine.run(new String[]{
                    "-fit-wordbox", inTxt.toString(),
                    "-output-format", "lyric",
                    "-uppercase",
                    "-out", outDir.toString(),
                    inMid.toString()
            });
            assertEquals(0, rc, "CLI -fit-wordbox exit code");
            byte[] cliOut = Files.readAllBytes(outDir.resolve("masked.mid"));
            MidiFixer.PreviewData cliPrev = MidiFixer.buildPreview(cliOut, new MidiFixer.Options());
            assertEquals(MidiFixer.InputLyricSource.LYRIC, cliPrev.detectedSource, "CLI converted to LYRIC");
            assertTrue(cliPrev.afterText.contains("TUTTA VITA CU TTE"), "CLI fitted + uppercased");
        } finally {
            deleteTree(tmpDir);
        }
        passed++;
    }

    private static void testKaraokeSlashAndBackslashNewlines() throws Exception {
        byte[] karSmf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "/Prima riga".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "/Seconda ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "1/2 ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "xt/".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Se".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\\Terza strofa".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "//Quarta".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\\/Quinta\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "/Sesta".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "/All rights reserved".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "\\".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Settima".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));

        MidiFixer.Options opts = new MidiFixer.Options();
        MidiFixer.Result res = MidiFixer.fixBytes(karSmf, opts);
        assertTrue(res.validMidi && res.modified(), "kar '/' and '\\' fixed");

        MidiFixer.PreviewData prev = MidiFixer.buildPreview(karSmf, opts);
        String beforeMarked = MidiFixer.renderPreviewEvents(prev.beforeEvents, true, false);
        assertTrue(beforeMarked.contains("[/]\n"), "before preview renders [/] marker");
        assertTrue(beforeMarked.contains("[\\]\n"), "before preview renders [\\] marker");

        String after = MidiFixer.renderPreviewEvents(prev.afterEvents, false, false);
        assertEquals("Prima riga\nSeconda 1/2 xt/Se\nTerza strofa\nQuarta\nQuinta\nSesta\nSettima",
                after, "slash/backslash normalized to single 0D, leading/duplicates/All rights reserved stripped, 1/2 and xt/Se preserved");

        // Chords (D/F#) and Soft Karaoke metadata (@T Title / Artist) must remain untouched
        byte[] metaChordSmf = buildSmf(buildTrack(
                metaEvent(0, 0x01, "@KMIDI KARAOKE FILE".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "@TTitle / Artist".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "D/F#".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "/Ciao".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Result mcRes = MidiFixer.fixBytes(metaChordSmf, opts);
        assertTrue(mcRes.validMidi && mcRes.modified(), "Soft Karaoke text '/' fixed");
        MidiFixer.PreviewData mcPrev = MidiFixer.buildPreview(metaChordSmf, opts);
        String mcAfterAll = MidiFixer.renderPreviewEvents(mcPrev.afterEvents, false, true);
        assertTrue(mcAfterAll.contains("@TTitle / Artist"), "Soft Karaoke metadata '/' preserved");
        assertTrue(mcAfterAll.contains("D/F#"), "chord 'D/F#' preserved");
        assertTrue(mcAfterAll.contains("\nCiao"), "lyric '/Ciao' converted to newline");
        passed++;
    }

    private static byte[] wordBoxSysEx(int delta, int cmd, String text) {
        byte[] tb = text.getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVlq(out, delta);
        out.write(0xF0);
        writeVlq(out, 5 + tb.length + 1);
        out.write(0x00);
        out.write(0x20);
        out.write(0x24);
        out.write(0x00);
        out.write(cmd & 0xFF);
        out.write(tb, 0, tb.length);
        out.write(0xF7);
        return out.toByteArray();
    }

    private static void testWordBoxExportEditingRetimingAndSyncChords() throws Exception {
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x01, "%Am7".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Prima ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "riga\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "Seconda".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.Options opt = new MidiFixer.Options();
        opt.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, opt);
        assertTrue(prev.fixResult.modified(), "Export to WORDBOX should modify SMF");
        assertTrue(containsByteSequence(prev.baseAfterBytes,
                new byte[]{0x00, 0x20, 0x24, 0x00, 0x08, (byte) 0xF7}),
                "WORDBOX export should emit 00 08 sync SysEx");
        assertTrue(containsByteSequence(prev.baseAfterBytes,
                new byte[]{0x00, 0x20, 0x24, 0x00, 0x01, 'A', 'm', '7', (byte) 0xF7}),
                "WORDBOX export should convert chords to 00 01 SysEx");
        assertEquals(1, prev.hiddenChordCount, "WORDBOX 00 01 chord should be hidden by default");

        // Verify full lines are written in 04..07 SysEx (no line break per syllable) + M-Live header
        assertTrue(containsByteSequence(prev.baseAfterBytes,
                new byte[]{0x00, 0x20, 0x24, 0x00, 0x44, (byte) 0xF7}),
                "WORDBOX export should emit M-Live init header 00 44");
        assertTrue(containsByteSequence(prev.baseAfterBytes,
                new byte[]{0x00, 0x20, 0x24, 0x00, 0x04, 'P', 'r', 'i', 'm', 'a', ' ', 'r', 'i', 'g', 'a', '\r', (byte) 0xF7}),
                "First WORDBOX 00 04 line SysEx must contain full line 'Prima riga\\r'");
        assertTrue(containsByteSequence(prev.baseAfterBytes,
                new byte[]{0x00, 0x20, 0x24, 0x00, 0x05, 'S', 'e', 'c', 'o', 'n', 'd', 'a', (byte) 0xF7}),
                "Second WORDBOX 00 05 line SysEx must contain 'Seconda'");

        // In preview, CC 31 expands WORDBOX lines into 3 syllable PreviewEvents (for red first-letter markers)
        List<MidiFixer.PreviewEvent> wbEvents = new ArrayList<MidiFixer.PreviewEvent>();
        for (MidiFixer.PreviewEvent pe : prev.afterEvents) {
            if (!pe.chord && pe.metaType == MidiFixer.META_WORDBOX) {
                wbEvents.add(pe);
            }
        }
        assertEquals(3, wbEvents.size(), "Preview must show all 3 syllables via CC 31 highlights");
        assertEquals("Prima ", new String(wbEvents.get(0).payload, StandardCharsets.ISO_8859_1),
                "Preview syllable 0 must be 'Prima '");
        assertEquals("riga\r", new String(wbEvents.get(1).payload, StandardCharsets.ISO_8859_1),
                "Preview syllable 1 must be 'riga\\r'");
        assertEquals("Seconda", new String(wbEvents.get(2).payload, StandardCharsets.ISO_8859_1),
                "Preview syllable 2 must be 'Seconda'");
        assertEquals(wbEvents.get(0).key(), wbEvents.get(1).key(),
                "Syllables of the same WORDBOX line must share the parent 04..07 event key");

        // Verify per-syllable CC 31 (B0 1F) highlights are emitted for "Prima " (6), "riga" (10), "Seconda" (7)
        assertTrue(containsByteSequence(prev.baseAfterBytes, new byte[]{(byte) 0xB0, 0x1F, 0x06}),
                "WORDBOX export must emit CC31=6 for first syllable 'Prima '");
        assertTrue(containsByteSequence(prev.baseAfterBytes, new byte[]{(byte) 0xB0, 0x1F, 0x0A}),
                "WORDBOX export must emit CC31=10 for second syllable 'riga'");
        assertTrue(containsByteSequence(prev.baseAfterBytes, new byte[]{(byte) 0xB0, 0x1F, 0x07}),
                "WORDBOX export must emit CC31=7 for 'Seconda'");

        // Verify round-trip WORDBOX -> Tune1000 recovers all 3 syllables with exact ticks!
        MidiFixer.Options rtOpt = new MidiFixer.Options();
        rtOpt.inputSource = MidiFixer.InputLyricSource.WORDBOX;
        rtOpt.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.PreviewData rtPrev = MidiFixer.buildPreview(prev.baseAfterBytes, rtOpt);
        List<MidiFixer.PreviewEvent> rtLyrics = new ArrayList<MidiFixer.PreviewEvent>();
        for (MidiFixer.PreviewEvent pe : rtPrev.afterEvents) {
            if (!pe.chord && pe.metaType == MidiFixer.META_LYRIC) {
                rtLyrics.add(pe);
            }
        }
        assertEquals(3, rtLyrics.size(), "WORDBOX -> Tune1000 round-trip must recover all 3 syllables via CC31");
        assertEquals("Prima ", new String(rtLyrics.get(0).payload, StandardCharsets.ISO_8859_1),
                "Round-trip syllable 0");
        assertEquals("riga\r", new String(rtLyrics.get(1).payload, StandardCharsets.ISO_8859_1),
                "Round-trip syllable 1");
        assertEquals("Seconda", new String(rtLyrics.get(2).payload, StandardCharsets.ISO_8859_1),
                "Round-trip syllable 2");
        assertTrue(rtLyrics.get(1).tick > rtLyrics.get(0).tick,
                "Round-trip syllable 1 must preserve later tick than syllable 0");

        Map<Long, byte[]> overrides = new LinkedHashMap<Long, byte[]>();
        overrides.put(Long.valueOf(wbEvents.get(0).key()), "MODIFICATA riga\r".getBytes(StandardCharsets.ISO_8859_1));
        Set<Long> removed = new LinkedHashSet<Long>();
        removed.add(Long.valueOf(wbEvents.get(2).key()));
        List<MidiFixer.InsertedEvent> inserted = new ArrayList<MidiFixer.InsertedEvent>();
        inserted.add(new MidiFixer.InsertedEvent(
                wbEvents.get(0).trackIndex, wbEvents.get(0).tick + 150,
                MidiFixer.META_WORDBOX, "NUOVA".getBytes(StandardCharsets.ISO_8859_1), 0));

        byte[] edited = MidiFixer.applyEditedEvents(prev.baseAfterBytes, overrides, removed, inserted);
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(edited));
        assertTrue(seq.getTracks().length == 1, "Edited WORDBOX MIDI must remain valid SMF");

        MidiFixer.Options readOpt = new MidiFixer.Options();
        readOpt.inputSource = MidiFixer.InputLyricSource.WORDBOX;
        MidiFixer.PreviewData afterEdit = MidiFixer.buildPreview(edited, readOpt);
        assertEquals("MODIFICATA riga\nNUOVA", afterEdit.beforeText,
                "All WORDBOX edits (override, remove, insert) must persist");

        // Also verify retiming and syllable replacement on WORDBOX SysEx
        List<MidiFixer.SyllableMove> moves = new ArrayList<MidiFixer.SyllableMove>();
        moves.add(new MidiFixer.SyllableMove(wbEvents.get(0).trackIndex, wbEvents.get(0).eventIndex,
                40, "RETIMED ".getBytes(StandardCharsets.ISO_8859_1)));
        byte[] retimed = MidiFixer.applySyllableRetiming(prev.baseAfterBytes, moves);
        MidiFixer.PreviewData afterRetime = MidiFixer.buildPreview(retimed, readOpt);
        assertTrue(afterRetime.beforeText.contains("RETIMED "),
                "applySyllableRetiming must persist WORDBOX text/tick changes");

        Set<Long> allKeys = new LinkedHashSet<Long>();
        for (MidiFixer.PreviewEvent pe : wbEvents) {
            allKeys.add(Long.valueOf(pe.key()));
        }
        List<MidiFixer.SyllableSpec> specs = new ArrayList<MidiFixer.SyllableSpec>();
        specs.add(new MidiFixer.SyllableSpec(0, 20, MidiFixer.META_WORDBOX,
                "SOSTITUITA".getBytes(StandardCharsets.ISO_8859_1)));
        byte[] replaced = MidiFixer.replaceSyllables(prev.baseAfterBytes, allKeys, 0, specs);
        MidiFixer.PreviewData afterReplace = MidiFixer.buildPreview(replaced, readOpt);
        assertEquals("SOSTITUITA", afterReplace.beforeText,
                "replaceSyllables must persist WORDBOX replacements");
        passed++;
    }

    private static void testMixageKaraokeFormatsInputAndOutput() throws Exception {
        // 1. Soft Karaoke output: @KMIDI KARAOKE FILE + @V0100 + \ + / (and \ on 5th line)
        byte[] fiveLines = buildSmf(buildTrack(
                metaEvent(0, 0x05, "L1\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "L2\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "L3\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "L4\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "L5".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.Options karOpt = new MidiFixer.Options();
        karOpt.outputFormat = MidiFixer.OutputLyricFormat.SOFT_KARAOKE;
        MidiFixer.Result karRes = MidiFixer.fixBytes(fiveLines, karOpt);
        assertTrue(karRes.modified(), "Soft Karaoke conversion should modify SMF");
        assertTrue(containsByteSequence(karRes.outputBytes, "@KMIDI KARAOKE FILE".getBytes(StandardCharsets.ISO_8859_1)),
                "Soft Karaoke output should include @KMIDI KARAOKE FILE header");
        assertTrue(containsByteSequence(karRes.outputBytes, "\\L5".getBytes(StandardCharsets.ISO_8859_1)),
                "Soft Karaoke output should start a new paragraph (\\) after 4 lines");
        MidiFixer.Options karIn = new MidiFixer.Options();
        karIn.inputSource = MidiFixer.InputLyricSource.SOFT_KARAOKE;
        karIn.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.PreviewData karPrev = MidiFixer.buildPreview(karRes.outputBytes, karIn);
        assertEquals("L1\nL2\nL3\nL4\nL5", karPrev.afterText,
                "Soft Karaoke -> Tune1000 round-trip should preserve all 5 lines cleanly");

        // 2. Tune1000 & Generalmusic WX chord formatting + Yamaha XF chord types
        byte[] withChords = buildSmf(buildTrack(
                metaEvent(0, 0x01, "D#/F".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "C1+5".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x01, "G1+2+5".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(10, 0x05, "Ciao ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "mondo".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.Options tuneOpt = new MidiFixer.Options();
        tuneOpt.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.PreviewData tunePrev = MidiFixer.buildPreview(withChords, tuneOpt);
        assertEquals(3, tunePrev.hiddenChordCount, "D#/F, C1+5, G1+2+5 (Yamaha XF) must all be recognized as chords");
        assertTrue(containsByteSequence(tunePrev.baseAfterBytes, "%D#/F".getBytes(StandardCharsets.ISO_8859_1)),
                "Tune1000 output should prefix chords with %");

        MidiFixer.Options wxOpt = new MidiFixer.Options();
        wxOpt.outputFormat = MidiFixer.OutputLyricFormat.GENERALMUSIC_WX;
        MidiFixer.Result wxRes = MidiFixer.fixBytes(tunePrev.baseAfterBytes, wxOpt);
        assertTrue(!containsByteSequence(wxRes.outputBytes, "%D#/F".getBytes(StandardCharsets.ISO_8859_1)),
                "Generalmusic WX output should strip % prefix from chords");
        assertTrue(containsByteSequence(wxRes.outputBytes, "D#/F".getBytes(StandardCharsets.ISO_8859_1)),
                "Generalmusic WX output should preserve clean chord text");

        // 3. Solton input (< and %) and Solton output (< + CC 31 + %)
        byte[] soltonIn = buildSmf(buildTrack(
                metaEvent(0, 0x05, "<THIS IS AN EXAMPLE".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "%Emin".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "<THE END".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.Options solReadOpt = new MidiFixer.Options();
        solReadOpt.inputSource = MidiFixer.InputLyricSource.SOLTON;
        solReadOpt.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.PreviewData solPrev = MidiFixer.buildPreview(soltonIn, solReadOpt);
        assertEquals("THIS IS AN EXAMPLE\nTHE END", solPrev.afterText,
                "Solton < prefixes should become clean line breaks and %Emin hidden as chord");
        assertEquals(1, solPrev.hiddenChordCount, "Solton %Emin should be recognized as chord");

        MidiFixer.Options solOutOpt = new MidiFixer.Options();
        solOutOpt.outputFormat = MidiFixer.OutputLyricFormat.SOLTON;
        MidiFixer.Result solOut = MidiFixer.fixBytes(withChords, solOutOpt);
        assertTrue(containsByteSequence(solOut.outputBytes, "<Ciao mondo".getBytes(StandardCharsets.ISO_8859_1)),
                "Solton output should emit < prefixed line events");
        assertTrue(containsByteSequence(solOut.outputBytes, new byte[]{(byte) 0xB0, 0x1F}),
                "Solton output should emit CC 31 highlight events");
        assertTrue(containsByteSequence(solOut.outputBytes, "%D#/F".getBytes(StandardCharsets.ISO_8859_1)),
                "Solton output should emit % prefixed chord lyric events");
        passed++;
    }

    private static void testReviewFixesAndGeneralmusicWxUnderscore() throws Exception {
        // 1. Solton CC31 highlight timing preserved when converting to Tune1000
        byte[] soltonWithCc31 = buildSmf(buildTrack(
                metaEvent(0, 0x05, "<THIS IS".getBytes(StandardCharsets.ISO_8859_1)),
                new byte[]{100, (byte) 0xB0, 0x1F, 4},
                new byte[]{50, (byte) 0xB0, 0x1F, 7},
                endOfTrack(10)
        ));
        MidiFixer.Options solToTune = new MidiFixer.Options();
        solToTune.inputSource = MidiFixer.InputLyricSource.SOLTON;
        solToTune.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.PreviewData solExp = MidiFixer.buildPreview(soltonWithCc31, solToTune);
        assertEquals("THIS IS", solExp.afterText, "Solton CC31 expanded text");
        assertEquals(2, solExp.afterEvents.size(), "Solton CC31 should split into 2 timed syllables");
        assertEquals(100L, solExp.afterEvents.get(0).tick, "First syllable at CC31 tick 100");
        assertEquals(150L, solExp.afterEvents.get(1).tick, "Second syllable at CC31 tick 150");
        assertTrue(!containsByteSequence(solExp.baseAfterBytes, new byte[]{(byte) 0xB0, 0x1F}),
                "Old CC31 events must be removed when converting out of Solton");

        // 2. Soft Karaoke: multi-line event split, space-only event preserved, sung "Am" not hidden as chord
        byte[] skEdge = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Riga1\rRiga2".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, " ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "Am".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options toSk = new MidiFixer.Options();
        toSk.outputFormat = MidiFixer.OutputLyricFormat.SOFT_KARAOKE;
        MidiFixer.Result skRes = MidiFixer.fixBytes(skEdge, toSk);
        MidiFixer.Options skBack = new MidiFixer.Options();
        skBack.inputSource = MidiFixer.InputLyricSource.SOFT_KARAOKE;
        skBack.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.PreviewData skBackPrev = MidiFixer.buildPreview(skRes.outputBytes, skBack);
        assertEquals("Riga1\nRiga2 Am", skBackPrev.afterText,
                "Soft Karaoke round-trip must preserve multi-line split, space-only event, and sung 'Am'");

        // 3. Literal '<3' and '<verse>' must NOT lose their leading '<'
        byte[] literalAngle = buildSmf(buildTrack(
                metaEvent(0, 0x05, "<3 ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "<verse>".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData anglePrev = MidiFixer.buildPreview(literalAngle, new MidiFixer.Options());
        assertEquals("<3 <verse>", anglePrev.afterText, "Literal '<3' and '<verse>' preserved");

        // 4. WORDBOX 00 08 sync moves together with retimed syllable
        byte[] wbSyncSmf = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "Ciao"),
                wordBoxSysEx(0, 0x08, ""),
                wordBoxSysEx(100, 0x05, " mondo"),
                wordBoxSysEx(0, 0x08, ""),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData wbSyncPrev = MidiFixer.buildPreview(wbSyncSmf, new MidiFixer.Options());
        MidiFixer.PreviewEvent ev0 = wbSyncPrev.beforeEvents.get(0);
        List<MidiFixer.SyllableMove> moves = new ArrayList<MidiFixer.SyllableMove>();
        moves.add(new MidiFixer.SyllableMove(ev0.trackIndex, ev0.eventIndex, 40L, null));
        byte[] retimedWb = MidiFixer.applySyllableRetiming(wbSyncSmf, moves);
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(retimedWb));
        Track tr = seq.getTracks()[0];
        boolean foundSyncAt40 = false;
        boolean foundSyncAt0 = false;
        for (int i = 0; i < tr.size(); i++) {
            MidiEvent me = tr.get(i);
            byte[] mb = me.getMessage().getMessage();
            if (mb.length >= 6 && (mb[0] & 0xFF) == 0xF0 && (mb[5] & 0xFF) == 0x08) {
                if (me.getTick() == 40L) foundSyncAt40 = true;
                if (me.getTick() == 0L) foundSyncAt0 = true;
            }
        }
        assertTrue(foundSyncAt40 && !foundSyncAt0, "WORDBOX 00 08 sync must move with its syllable to tick 40");

        // 5. Generalmusic WX '_' syllable separator, ASCII apostrophe accents, and spaced chords
        byte[] wxSrc = buildSmf(buildTrack(
                metaEvent(0, 0x01, "%Cm7".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "stru".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "men".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "to ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(50, 0x05, "perch\u00e8".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options toWx = new MidiFixer.Options();
        toWx.outputFormat = MidiFixer.OutputLyricFormat.GENERALMUSIC_WX;
        MidiFixer.Result wxOut = MidiFixer.fixBytes(wxSrc, toWx);
        assertTrue(containsByteSequence(wxOut.outputBytes, "stru_".getBytes(StandardCharsets.ISO_8859_1)),
                "WX output should append '_' between syllables of same word (stru_)");
        assertTrue(containsByteSequence(wxOut.outputBytes, "men_".getBytes(StandardCharsets.ISO_8859_1)),
                "WX output should append '_' between syllables of same word (men_)");
        assertTrue(containsByteSequence(wxOut.outputBytes, "perche'".getBytes(StandardCharsets.ISO_8859_1)),
                "WX output should convert accented vowels to ASCII + apostrophe");
        assertTrue(containsByteSequence(wxOut.outputBytes, "C min7".getBytes(StandardCharsets.ISO_8859_1)),
                "WX output should format chords in GEM WX style (C min7)");

        // WX input -> Tune1000 strips '_' and converts '¶' (0xB6) to newline
        MidiFixer.Options fromWx = new MidiFixer.Options();
        fromWx.inputSource = MidiFixer.InputLyricSource.GENERALMUSIC_WX;
        fromWx.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.PreviewData wxBack = MidiFixer.buildPreview(wxOut.outputBytes, fromWx);
        assertEquals("strumento perche'", wxBack.afterText,
                "WX input should strip syllable '_' markers cleanly");

        // Chord string format conversion: GEM WX -> WORDBOX, WORDBOX -> GEM WX, Tune1000/Solton, Italian -> English
        assertEquals("Cm7", MidiFixer.formatChordForOutput("C min7", MidiFixer.OutputLyricFormat.WORDBOX),
                "GEM WX 'C min7' -> WORDBOX 'Cm7'");
        assertEquals("C min7", MidiFixer.formatChordForOutput("Cm7", MidiFixer.OutputLyricFormat.GENERALMUSIC_WX),
                "WORDBOX 'Cm7' -> GEM WX 'C min7'");
        assertEquals("F#m/C#", MidiFixer.formatChordForOutput("F# min / C#", MidiFixer.OutputLyricFormat.WORDBOX),
                "GEM WX slash chord -> WORDBOX 'F#m/C#'");
        assertEquals("F# min/C#", MidiFixer.formatChordForOutput("F#m/C#", MidiFixer.OutputLyricFormat.GENERALMUSIC_WX),
                "WORDBOX slash chord -> GEM WX 'F# min/C#'");
        assertEquals("%Cm7", MidiFixer.formatChordForOutput("C min7", MidiFixer.OutputLyricFormat.TUNE1000),
                "GEM WX 'C min7' -> Tune1000 '%Cm7'");
        assertEquals("G7", MidiFixer.formatChordForOutput("G 7", MidiFixer.OutputLyricFormat.WORDBOX),
                "GEM WX 'G 7' -> WORDBOX 'G7'");
        assertEquals("G 7", MidiFixer.formatChordForOutput("G7", MidiFixer.OutputLyricFormat.GENERALMUSIC_WX),
                "WORDBOX 'G7' -> GEM WX 'G 7'");
        assertEquals("Cmaj7", MidiFixer.formatChordForOutput("C maj7", MidiFixer.OutputLyricFormat.WORDBOX),
                "GEM WX 'C maj7' -> WORDBOX 'Cmaj7'");
        assertEquals("Cm7b5", MidiFixer.formatChordForOutput("C min7-5", MidiFixer.OutputLyricFormat.WORDBOX),
                "GEM WX 'C min7-5' -> WORDBOX 'Cm7b5'");
        assertEquals("Cm7", MidiFixer.formatChordForOutput("Do min7", MidiFixer.OutputLyricFormat.WORDBOX),
                "Italian 'Do min7' -> WORDBOX 'Cm7'");
        assertEquals("%Dm G7", MidiFixer.formatChordForOutput("%Dm G7", MidiFixer.OutputLyricFormat.TUNE1000),
                "Space-separated chords '%Dm G7' stay separated on Tune1000 export");
        assertEquals("Cm7 G7", MidiFixer.formatChordForOutput("C min7 G 7", MidiFixer.OutputLyricFormat.WORDBOX),
                "Space-separated GEM WX chords 'C min7 G 7' -> 'Cm7 G7'");

        // Soft Karaoke export must NOT rewrite sung Italian word 'la' into chord 'A'
        byte[] italianKarSrc = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Canta ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(120, 0x05, "la ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(120, 0x05, "vita\r".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options toKar = new MidiFixer.Options();
        toKar.outputFormat = MidiFixer.OutputLyricFormat.SOFT_KARAOKE;
        MidiFixer.Result karRes = MidiFixer.fixBytes(italianKarSrc, toKar);
        assertTrue(containsByteSequence(karRes.outputBytes, "la ".getBytes(StandardCharsets.ISO_8859_1)),
                "Soft Karaoke export must preserve sung word 'la' without converting it to chord 'A'");

        // Explicit LYRIC export converts 'C min7' chords even when input lyrics are already FF 05
        MidiFixer.Options toLyric = new MidiFixer.Options();
        toLyric.outputFormat = MidiFixer.OutputLyricFormat.LYRIC;
        MidiFixer.Result lyricFromWx = MidiFixer.fixBytes(wxOut.outputBytes, toLyric);
        assertTrue(containsByteSequence(lyricFromWx.outputBytes, "Cm7".getBytes(StandardCharsets.ISO_8859_1)),
                "Explicit LYRIC export converts 'C min7' chord to 'Cm7'");

        // WX multi-chord phrase 'C G 7' must remain recognized as chord on re-export to Tune1000
        assertTrue(MidiFixer.isChordEvent(null, 0x01, "C G 7".getBytes(StandardCharsets.ISO_8859_1), true),
                "WX chord phrase 'C G 7' must be recognized as chord event");
        assertEquals("C G 7", MidiFixer.formatChordForOutput("%C G7", MidiFixer.OutputLyricFormat.GENERALMUSIC_WX),
                "Tune1000 '%C G7' -> GEM WX 'C G 7'");
        assertEquals("%C G7", MidiFixer.formatChordForOutput("C G 7", MidiFixer.OutputLyricFormat.TUNE1000),
                "GEM WX 'C G 7' -> Tune1000 '%C G7'");

        // Track named 'Chords' converts Italian 'Do'/'La' even on Soft Karaoke / Text export
        byte[] chordsTrackSrc = buildSmf(buildTrack(
                metaEvent(0, 0x03, "Chords".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "Do".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(120, 0x01, "La".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options toTextOut = new MidiFixer.Options();
        toTextOut.outputFormat = MidiFixer.OutputLyricFormat.TEXT;
        MidiFixer.Result textChordsRes = MidiFixer.fixBytes(chordsTrackSrc, toTextOut);
        assertTrue(containsByteSequence(textChordsRes.outputBytes, new byte[]{(byte) 0xFF, 0x01, 0x01, 'C'})
                        && containsByteSequence(textChordsRes.outputBytes, new byte[]{(byte) 0xFF, 0x01, 0x01, 'A'}),
                "Track named 'Chords' must convert 'Do'/'La' to 'C'/'A' on Text export");

        // Track named 'Lyrics and Chords' must preserve sung lyrics on Tune1000 export
        byte[] mixedTrackSrc = buildSmf(buildTrack(
                metaEvent(0, 0x03, "Lyrics and Chords".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "Hello ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "C min7".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(120, 0x05, "world\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "G 7".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options toTune1000 = new MidiFixer.Options();
        toTune1000.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.Result mixedRes = MidiFixer.fixBytes(mixedTrackSrc, toTune1000);
        assertTrue(containsByteSequence(mixedRes.outputBytes, "Hello ".getBytes(StandardCharsets.ISO_8859_1))
                        && !containsByteSequence(mixedRes.outputBytes, "%Hello".getBytes(StandardCharsets.ISO_8859_1))
                        && containsByteSequence(mixedRes.outputBytes, "%Cm7".getBytes(StandardCharsets.ISO_8859_1)),
                "Track named 'Lyrics and Chords' must preserve lyrics and convert chords on Tune1000 export");

        // Comma-separated lyric 'A, (yeah)' must NOT be misread as a chord
        assertTrue(!MidiFixer.isChordEvent(null, 0x01, "A, (yeah)".getBytes(StandardCharsets.ISO_8859_1), true),
                "Comma-separated lyric 'A, (yeah)' must not be misread as a chord");

        // Detached bass note in multi-chord phrase 'C G min / C#' binds bass to G min
        assertEquals("%C Gm/C#", MidiFixer.formatChordForOutput("C G min / C#", MidiFixer.OutputLyricFormat.TUNE1000),
                "Multi-chord phrase 'C G min / C#' must bind slash bass as '%C Gm/C#'");

        // Slash separator before a multi-token chord 'C G / A min7' must not steal 'A' as bass note
        assertTrue(MidiFixer.isChordEvent(null, 0x01, "C G / A min7".getBytes(StandardCharsets.ISO_8859_1), true),
                "Chord phrase 'C G / A min7' must remain recognized as a chord event");
        assertEquals("%C G / Am7", MidiFixer.formatChordForOutput("C G / A min7", MidiFixer.OutputLyricFormat.TUNE1000),
                "Slash separator in 'C G / A min7' must keep 'Am7' intact");

        // 6/9 chords must be recognized and exported with '%' marker on Tune1000
        assertTrue(MidiFixer.isChordEvent(null, 0x01, "C6/9".getBytes(StandardCharsets.ISO_8859_1), true),
                "Chord 'C6/9' must be recognized as a chord event");
        assertEquals("%C6/9", MidiFixer.formatChordForOutput("C6/9", MidiFixer.OutputLyricFormat.TUNE1000),
                "Chord 'C6/9' -> Tune1000 '%C6/9'");

        // Dash separator must not turn 'A' into minor 'Am' in 'C G / A - D', while 'C G - 7' stays Gm7
        assertEquals("%C G/A - D", MidiFixer.formatChordForOutput("C G / A - D", MidiFixer.OutputLyricFormat.TUNE1000),
                "Standalone dash separator must not become minor suffix in 'C G / A - D'");
        assertTrue(MidiFixer.isChordEvent(null, 0x01, "C G - 7".getBytes(StandardCharsets.ISO_8859_1), true),
                "Spaced minor seventh 'C G - 7' must remain recognized as a chord event");
        assertEquals("%C Gm7", MidiFixer.formatChordForOutput("C G - 7", MidiFixer.OutputLyricFormat.TUNE1000),
                "Spaced minor seventh 'C G - 7' -> Tune1000 '%C Gm7'");
        assertEquals("C - - G7", MidiFixer.formatChordForOutput("C - - G7", MidiFixer.OutputLyricFormat.WORDBOX),
                "Consecutive dash separators 'C - - G7' must remain intact");

        // 6/9 slash chord transposition must transpose both root and bass ('C6/9/E' +2 -> 'D6/9/F#')
        assertEquals("D6/9/F#", MidiEditorModel.transposeChordSymbol("C6/9/E", 2, false),
                "Transpose 'C6/9/E' +2 -> 'D6/9/F#'");
        assertEquals("D6/9", MidiEditorModel.transposeChordSymbol("C6/9", 2, false),
                "Transpose 'C6/9' +2 -> 'D6/9'");

        // WX export must not double-format 'C G / A maj' into 'C G/A'
        byte[] wxSlashSrc = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Canta\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x01, "C G / A maj".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(120, 0x05, "ancora\r".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options toWxOpts = new MidiFixer.Options();
        toWxOpts.outputFormat = MidiFixer.OutputLyricFormat.GENERALMUSIC_WX;
        MidiFixer.Result wxSlashRes = MidiFixer.fixBytes(wxSlashSrc, toWxOpts);
        assertTrue(containsByteSequence(wxSlashRes.outputBytes, "C G / A".getBytes(StandardCharsets.ISO_8859_1)),
                "WX export must preserve 'C G / A' without double-formatting into 'C G/A'");

        // End-to-end SMF conversion: GEM WX -> WORDBOX converts chord SysEx string 'C min7' -> 'Cm7'
        MidiFixer.Options wxToWb = new MidiFixer.Options();
        wxToWb.inputSource = MidiFixer.InputLyricSource.GENERALMUSIC_WX;
        wxToWb.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
        MidiFixer.Result wbFromWx = MidiFixer.fixBytes(wxOut.outputBytes, wxToWb);
        assertTrue(containsByteSequence(wbFromWx.outputBytes, new byte[]{0x00, 0x20, 0x24, 0x00, 0x01, 'C', 'm', '7', (byte) 0xF7}),
                "GEM WX -> WORDBOX should emit WORDBOX chord SysEx 'Cm7'");
        assertTrue(!containsByteSequence(wbFromWx.outputBytes, "C min7".getBytes(StandardCharsets.ISO_8859_1)),
                "GEM WX -> WORDBOX should not leave 'C min7' unconverted");

        // MidiEditorModel convertAllChordsFormat converts 'C min7' -> 'Cm7' (WORDBOX) and back -> 'C min7' (GEM WX)
        MidiEditorModel wxChordModel = MidiEditorModel.parse(wxOut.outputBytes);
        wxChordModel.convertAllChordsFormat(MidiEditorModel.ChordFormat.WORDBOX_SYSEX);
        assertEquals("Cm7", MidiEditorModel.getChordText(wxChordModel.getChordEvents().get(0)),
                "ChordEditor convertAllChordsFormat to WORDBOX converts 'C min7' -> 'Cm7'");
        wxChordModel.convertAllChordsFormat(MidiEditorModel.ChordFormat.GENERALMUSIC_WX);
        assertEquals("C min7", MidiEditorModel.getChordText(wxChordModel.getChordEvents().get(0)),
                "ChordEditor convertAllChordsFormat to GENERALMUSIC_WX converts 'Cm7' -> 'C min7'");

        passed++;
    }

    private static void testPreviewPanelUndoUntilSave() throws Exception {
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Ciao ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "mon".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(200, 0x05, "do\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(300, 0x05, "bel".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(400, 0x05, "lo".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        Path tmp = Files.createTempFile("mnf-undo-", ".mid");
        try {
            Files.write(tmp, smf);
            MidiFixer.PreviewData preview = MidiFixer.buildPreview(smf, new MidiFixer.Options());
            final Throwable[] edtErr = new Throwable[1];
            javax.swing.SwingUtilities.invokeAndWait(() -> {
                try {
                    TextPreviewPanel panel = new TextPreviewPanel();
                    final java.util.Deque<byte[]> stagedHistory = new java.util.ArrayDeque<byte[]>();
                    final byte[][] savedHolder = new byte[1][];
                    panel.setSaveHandler((file, bytes) -> {
                        stagedHistory.push(savedHolder[0] != null ? savedHolder[0] : new byte[0]);
                        savedHolder[0] = bytes;
                        return true;
                    });
                    panel.setStagedUndoHandler(new TextPreviewPanel.StagedUndoHandler() {
                        @Override
                        public boolean canUndoStaged(Path file) {
                            return !stagedHistory.isEmpty();
                        }

                        @Override
                        public boolean onUndoStaged(Path file) {
                            if (stagedHistory.isEmpty()) return false;
                            byte[] prev = stagedHistory.pop();
                            savedHolder[0] = (prev.length == 0) ? null : prev;
                            return true;
                        }
                    });
                    panel.showPreview(tmp, preview);
                    assertTrue(!panel.canUndo(), "Undo stack must start empty");
                    assertTrue(!panel.hasUnsavedEdits(), "Panel must start clean");

                    java.lang.reflect.Field paneField = TextPreviewPanel.class.getDeclaredField("afterPane");
                    paneField.setAccessible(true);
                    javax.swing.JTextPane afterPane = (javax.swing.JTextPane) paneField.get(panel);
                    javax.swing.text.AbstractDocument doc = (javax.swing.text.AbstractDocument) afterPane.getDocument();

                    // Edit 1: replace across syllable boundaries ("mon" + "do" -> "casa")
                    doc.replace(5, 5, "casa", null);
                    assertEquals("Ciao casa\nbello", doc.getText(0, doc.getLength()), "Text after cross-syllable replace");
                    assertTrue(panel.canUndo(), "Undo must be available after edit 1");
                    assertTrue(panel.hasUnsavedEdits(), "Dirty must be true after edit 1");

                    // Edit 2: insert "!" at end
                    doc.insertString(doc.getLength(), "!", null);
                    assertEquals("Ciao casa\nbello!", doc.getText(0, doc.getLength()), "Text after edit 2");

                    // Undo step 1 -> reverts edit 2
                    assertTrue(panel.undo(), "First undo should succeed");
                    assertEquals("Ciao casa\nbello", doc.getText(0, doc.getLength()), "Text after first undo");
                    assertTrue(panel.canUndo(), "Undo still available for edit 1");
                    assertTrue(panel.hasUnsavedEdits(), "Still dirty after partial undo");

                    // Undo step 2 -> reverts edit 1, back to clean state
                    assertTrue(panel.undo(), "Second undo should succeed");
                    assertEquals("Ciao mondo\nbello", doc.getText(0, doc.getLength()), "Text restored to original after second undo");
                    assertTrue(!panel.canUndo(), "Undo stack empty after undoing all edits");
                    assertTrue(!panel.hasUnsavedEdits(), "Dirty cleared after undoing all edits");

                    // Cross-syllable replace again + Apply -> verify MIDI output is NOT scrambled
                    doc.replace(5, 5, "casa", null);
                    assertTrue(panel.applyPendingEdits(), "Apply edits should succeed");
                    assertTrue(savedHolder[0] != null, "Apply handler must receive edited MIDI bytes");
                    MidiFixer.PreviewData appliedPrev = MidiFixer.buildPreviewWithStagedAfter(
                            smf, savedHolder[0], new MidiFixer.Options());
                    assertEquals("Ciao casa\nbello", appliedPrev.afterText,
                            "Applied cross-syllable edit must not duplicate or scramble text");
                    assertTrue(panel.canUndo(), "Undo must remain available after Apply via staged undo");
                    assertTrue(panel.undo(), "Undo after Apply should revert staged edit");
                    assertTrue(savedHolder[0] == null, "Staged bytes should revert to original after staged undo");
                    assertTrue(!panel.canUndo(), "Undo empty after reverting staged edit");
                } catch (Throwable t) {
                    edtErr[0] = t;
                }
            });
            if (edtErr[0] != null) {
                if (edtErr[0] instanceof Exception) throw (Exception) edtErr[0];
                if (edtErr[0] instanceof Error) throw (Error) edtErr[0];
                throw new RuntimeException(edtErr[0]);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        passed++;
    }

    private static void testWordBoxEditRecalculatesCc31() throws Exception {
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x05, "Ciao ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "mon".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "do\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "bel".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "lo".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));
        MidiFixer.Options wbOpts = new MidiFixer.Options();
        wbOpts.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
        MidiFixer.PreviewData preview = MidiFixer.buildPreview(smf, wbOpts);
        assertEquals(5, preview.afterEvents.size(), "WORDBOX preview must expand 5 syllables from CC 31");

        Path tmp = Files.createTempFile("mnf-wb-cc31-", ".mid");
        try {
            Files.write(tmp, smf);
            final Throwable[] edtErr = new Throwable[1];
            final byte[][] stagedHolder = new byte[1][];
            javax.swing.SwingUtilities.invokeAndWait(() -> {
                try {
                    TextPreviewPanel panel = new TextPreviewPanel();
                    panel.setSaveHandler((file, bytes) -> {
                        stagedHolder[0] = bytes;
                        return true;
                    });
                    panel.showPreview(tmp, preview);

                    java.lang.reflect.Field paneField = TextPreviewPanel.class.getDeclaredField("afterPane");
                    paneField.setAccessible(true);
                    javax.swing.JTextPane afterPane = (javax.swing.JTextPane) paneField.get(panel);
                    javax.swing.text.AbstractDocument doc = (javax.swing.text.AbstractDocument) afterPane.getDocument();

                    // Insert "bellissimo " after "Ciao " (adds 11 chars to syllable 1)
                    doc.insertString(5, "bellissimo ", null);
                    assertEquals("Ciao bellissimo mondo\nbello", doc.getText(0, doc.getLength()),
                            "Text after inserting chars into WORDBOX syllable");
                    assertTrue(panel.applyPendingEdits(), "Apply WORDBOX edit should succeed");
                    assertTrue(stagedHolder[0] != null, "Staged WORDBOX MIDI bytes must be produced");
                } catch (Throwable t) {
                    edtErr[0] = t;
                }
            });
            if (edtErr[0] != null) {
                if (edtErr[0] instanceof Exception) throw (Exception) edtErr[0];
                if (edtErr[0] instanceof Error) throw (Error) edtErr[0];
                throw new RuntimeException(edtErr[0]);
            }

            MidiFixer.PreviewData afterEdit = MidiFixer.buildPreviewWithStagedAfter(smf, stagedHolder[0], wbOpts);
            assertEquals("Ciao bellissimo mondo\nbello", afterEdit.afterText,
                    "Re-parsed WORDBOX text must match edited text");
            assertEquals(5, afterEdit.afterEvents.size(), "All 5 WORDBOX syllables must be preserved");
            assertEquals("Ciao bellissimo ", new String(afterEdit.afterEvents.get(0).payload, StandardCharsets.ISO_8859_1),
                    "Syllable 1 must have recalculated CC 31 length (16)");
            assertEquals("mon", new String(afterEdit.afterEvents.get(1).payload, StandardCharsets.ISO_8859_1),
                    "Syllable 2 must stay aligned at 'mon' (CC 31 = 19)");
            assertEquals("do\r", new String(afterEdit.afterEvents.get(2).payload, StandardCharsets.ISO_8859_1),
                    "Syllable 3 must stay aligned at 'do\\r' (CC 31 = 21)");
            assertEquals("bel", new String(afterEdit.afterEvents.get(3).payload, StandardCharsets.ISO_8859_1),
                    "Line 2 syllable 1 must remain 'bel'");
            assertEquals("lo", new String(afterEdit.afterEvents.get(4).payload, StandardCharsets.ISO_8859_1),
                    "Line 2 syllable 2 must remain 'lo'");

            // Also verify deleting line 0 completely removes its 00 08 sync & CC 31 without shifting line 1
            final byte[][] stagedAfterDel = new byte[1][];
            javax.swing.SwingUtilities.invokeAndWait(() -> {
                try {
                    TextPreviewPanel panel = new TextPreviewPanel();
                    panel.setSaveHandler((file, bytes) -> {
                        stagedAfterDel[0] = bytes;
                        return true;
                    });
                    panel.showPreview(tmp, preview);
                    java.lang.reflect.Field paneField = TextPreviewPanel.class.getDeclaredField("afterPane");
                    paneField.setAccessible(true);
                    javax.swing.JTextPane afterPane = (javax.swing.JTextPane) paneField.get(panel);
                    javax.swing.text.AbstractDocument doc = (javax.swing.text.AbstractDocument) afterPane.getDocument();
                    String txt = doc.getText(0, doc.getLength());
                    int nl = txt.indexOf('\n');
                    doc.remove(0, nl + 1);
                    assertTrue(panel.applyPendingEdits(), "Apply after deleting WORDBOX line 0 should succeed");
                } catch (Throwable t) {
                    edtErr[0] = t;
                }
            });
            if (edtErr[0] != null) {
                if (edtErr[0] instanceof Exception) throw (Exception) edtErr[0];
                if (edtErr[0] instanceof Error) throw (Error) edtErr[0];
                throw new RuntimeException(edtErr[0]);
            }
            MidiFixer.PreviewData afterDel = MidiFixer.buildPreviewWithStagedAfter(smf, stagedAfterDel[0], wbOpts);
            assertEquals("bello", afterDel.afterText, "Deleting line 0 must leave line 1 text intact");
            assertEquals(2, afterDel.afterEvents.size(), "Deleting line 0 must preserve line 1's 2 syllables");
            assertEquals("bel", new String(afterDel.afterEvents.get(0).payload, StandardCharsets.ISO_8859_1),
                    "Line 1 syllable 1 must remain 'bel'");
            assertEquals("lo", new String(afterDel.afterEvents.get(1).payload, StandardCharsets.ISO_8859_1),
                    "Line 1 syllable 2 must remain 'lo'");
        } finally {
            Files.deleteIfExists(tmp);
        }
        passed++;
    }

    private static void testAccentsToApostropheOption() throws Exception {
        assertEquals("a'e'e'i'o'u' A'E'E'I'O'U'",
                MidiFixer.convertAccentsToApostrophe("\u00E0\u00E8\u00E9\u00EC\u00F2\u00F9 \u00C0\u00C8\u00C9\u00CC\u00D2\u00D9"),
                "Lowercase and uppercase accented vowels must convert to letter+apostrophe");

        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x01, "@TPerch\u00E9 \u00C8 Cos\u00EC".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(0, 0x05, "Per".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(100, 0x05, "ch\u00E9 ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(200, 0x05, "\u00C8 ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(300, 0x05, "cos\u00EC\r".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(400, 0x05, "pi\u00F9 ".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(500, 0x05, "\u00D2ggi".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(10)
        ));

        // 1. Accents -> apostrophe only (preserves case and Soft Karaoke metadata)
        MidiFixer.Options opt = new MidiFixer.Options();
        opt.accentsToApostrophe = true;
        MidiFixer.PreviewData prev = MidiFixer.buildPreview(smf, opt);
        assertEquals("Perche' E' cosi'\npiu' O'ggi", prev.afterText,
                "Accents converted to letter+apostrophe preserving case");

        // 2. Combined with uppercase + WORDBOX export -> CC 31 lengths must include added apostrophes
        MidiFixer.Options optWbUpper = new MidiFixer.Options();
        optWbUpper.accentsToApostrophe = true;
        optWbUpper.uppercaseOutput = true;
        optWbUpper.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
        MidiFixer.PreviewData wbPrev = MidiFixer.buildPreview(smf, optWbUpper);
        assertEquals("PERCHE' E' COSI'\nPIU' O'GGI", wbPrev.afterText,
                "Accents + uppercase + WORDBOX combined output");
        assertEquals("CHE' ", new String(wbPrev.afterEvents.get(1).payload, StandardCharsets.ISO_8859_1),
                "WORDBOX CC 31 syllable must include added apostrophe");

        // 3. Undefined Windows-1252 bytes in untouched lyric events must not be overwritten with '?'
        byte[] rawUndefined = new byte[]{'A', (byte) 0x81, 'B'};
        byte[] smfRaw = buildSmf(buildTrack(
                metaEvent(0, 0x05, rawUndefined),
                endOfTrack(10)
        ));
        MidiFixer.Result rawRes = MidiFixer.fixBytes(smfRaw, opt);
        assertEquals(0, rawRes.totalFixes(), "Untouched lyric with 0x81 must not be rewritten");

        // 4. CLI flag -accents-apostrophe
        Path dir = Files.createTempDirectory("mnf-acc-cli-");
        try {
            Path f = dir.resolve("song.mid");
            Files.write(f, smf);
            int rc = CommandLine.run(new String[]{"-accents-apostrophe", f.toString()});
            assertEquals(0, rc, "CLI -accents-apostrophe exit code");
            byte[] out = Files.readAllBytes(f);
            MidiFixer.PreviewData afterCli = MidiFixer.buildPreview(out, new MidiFixer.Options());
            assertEquals("Perche' E' cosi'\npiu' O'ggi", afterCli.beforeText,
                    "CLI -accents-apostrophe saved converted text");
        } finally {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (java.io.IOException ignored) {}
            });
        }
        passed++;
    }

    private static void testFreeTextInsertionStartAndEnd() throws Exception {
        byte[] smf = buildSmf(buildTrack(
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),
                metaEvent(0, 0x05, "Cia".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(240, new byte[]{(byte) 0x80, 60, 0}),
                rawEvent(240, new byte[]{(byte) 0x90, 64, 100}),
                metaEvent(0, 0x05, "o".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(240, new byte[]{(byte) 0x80, 64, 0}),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData before = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        Set<Long> origKeys = new LinkedHashSet<Long>();
        List<MidiFixer.SyllableSpec> specs = new ArrayList<MidiFixer.SyllableSpec>();
        // Free text at tick 0 (start of song, before any note)
        specs.add(new MidiFixer.SyllableSpec(0, 0L, MidiFixer.META_LYRIC,
                "TITOLO BRANO\r".getBytes(StandardCharsets.ISO_8859_1)));
        for (MidiFixer.PreviewEvent ev : before.beforeEvents) {
            long key = (((long) ev.trackIndex) << 32) | (ev.eventIndex & 0xFFFFFFFFL);
            origKeys.add(Long.valueOf(key));
            specs.add(new MidiFixer.SyllableSpec(ev.trackIndex, ev.tick, ev.metaType, ev.payload));
        }
        // Free text at the end of song (after last note + EOT)
        long endTick = 2000L;
        specs.add(new MidiFixer.SyllableSpec(0, endTick, MidiFixer.META_LYRIC,
                "\rFINE".getBytes(StandardCharsets.ISO_8859_1)));

        byte[] updated = MidiFixer.replaceSyllables(smf, origKeys, 0, specs);
        MidiFixer.PreviewData after = MidiFixer.buildPreview(updated, new MidiFixer.Options());
        assertEquals("TITOLO BRANO\nCiao\nFINE", after.beforeText,
                "Free text inserted at start (tick 0) and end (after EOT)");
        assertEquals(0L, after.beforeEvents.get(0).tick, "Start free text at tick 0");
        assertEquals(endTick, after.beforeEvents.get(after.beforeEvents.size() - 1).tick,
                "End free text at tick 2000");
        // Verify MIDI sequence is still valid and EOT >= endTick
        Sequence seq = MidiSystem.getSequence(new ByteArrayInputStream(updated));
        assertTrue(seq.getTickLength() >= endTick, "Sequence tick length extended to cover end free text");
        passed++;
    }

    private static boolean containsByteSequence(byte[] haystack, byte[] needle) {
        if (haystack == null || needle == null || needle.length == 0 || haystack.length < needle.length) {
            return false;
        }
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static void writeVlq(ByteArrayOutputStream out, long value) {
        byte[] tmp = new byte[5];
        int n = 0;
        tmp[n++] = (byte) (value & 0x7F);
        value >>>= 7;
        while (value > 0) {
            tmp[n++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        for (int i = n - 1; i >= 0; i--) {
            out.write(tmp[i]);
        }
    }

    private static void writeBE32(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeLE32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void testSingleUnsyncedTextEventIgnored() throws Exception {
        // 1. Format 0 with a single unsynced FF 01 Text event containing CRLF -> NOT "Da correggere"
        byte[] singleTextFmt0 = buildSmf(buildTrack(
                metaEvent(0, 0x01, "Riga 1\r\nRiga 2\r\nRiga 3".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(240, new byte[]{(byte) 0x80, 60, 0}),
                endOfTrack(0)
        ));
        MidiFixer.Options optAuto = new MidiFixer.Options();
        MidiFixer.Result resFmt0 = MidiFixer.fixBytes(singleTextFmt0, optAuto);
        assertTrue(resFmt0.validMidi, "single text fmt0 valid");
        assertTrue(!resFmt0.modified(), "single unsynced text fmt0 must NOT be marked modified/Da correggere");
        assertEquals(0, resFmt0.totalFixes(), "single unsynced text fmt0 has 0 fixes");
        assertTrue(resFmt0.unsyncedSingleText, "unsyncedSingleText flag set for fmt0");

        // 2. Format 1 with a single unsynced FF 01 Text event -> NOT "Da correggere" (no Format 0 conversion)
        byte[] singleTextFmt1 = buildSmf(
                buildTrack(
                        metaEvent(0, 0x01, "Testo non sincronizzato\r\nSeconda riga".getBytes(StandardCharsets.ISO_8859_1)),
                        endOfTrack(0)
                ),
                buildTrack(
                        rawEvent(480, new byte[]{(byte) 0x90, 64, 100}),
                        rawEvent(240, new byte[]{(byte) 0x80, 64, 0}),
                        endOfTrack(0)
                )
        );
        MidiFixer.Result resFmt1 = MidiFixer.fixBytes(singleTextFmt1, optAuto);
        assertTrue(resFmt1.validMidi, "single text fmt1 valid");
        assertTrue(!resFmt1.modified(), "single unsynced text fmt1 must NOT be marked modified/Da correggere");
        assertTrue(!resFmt1.convertedToFormat0, "single unsynced text fmt1 not converted to Format 0");
        assertTrue(resFmt1.unsyncedSingleText, "unsyncedSingleText flag set for fmt1");

        // 3. Synchronized Text (2+ FF 01 events) -> still fixed normally
        byte[] syncedText = buildSmf(buildTrack(
                metaEvent(0, 0x01, "Prima\r\n".getBytes(StandardCharsets.ISO_8859_1)),
                metaEvent(240, 0x01, "Seconda".getBytes(StandardCharsets.ISO_8859_1)),
                endOfTrack(0)
        ));
        MidiFixer.Result resSynced = MidiFixer.fixBytes(syncedText, optAuto);
        assertTrue(resSynced.validMidi && resSynced.modified(), "2+ FF 01 events still fixed");
        assertTrue(!resSynced.unsyncedSingleText, "2+ FF 01 events not unsyncedSingleText");
        assertEquals(1, resSynced.textFixes, "2+ FF 01 event CRLF fixed");

        // 4. Explicit InputLyricSource (regardless of karaoke format) still ignores single unsynced text
        MidiFixer.Options optExplicitText = new MidiFixer.Options();
        optExplicitText.inputSource = MidiFixer.InputLyricSource.TEXT;
        MidiFixer.Result resExplicit = MidiFixer.fixBytes(singleTextFmt0, optExplicitText);
        assertTrue(resExplicit.validMidi && !resExplicit.modified(), "explicit TEXT input also ignores single unsynced FF 01");
        assertTrue(resExplicit.unsyncedSingleText, "explicit TEXT input flags unsyncedSingleText");

        // 5. Explicit OutputLyricFormat (e.g. TUNE1000 / WORDBOX) with AUTO input still ignores single unsynced Text
        MidiFixer.Options optOutTune = new MidiFixer.Options();
        optOutTune.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
        MidiFixer.Result resOutTune = MidiFixer.fixBytes(singleTextFmt0, optOutTune);
        assertTrue(resOutTune.validMidi && !resOutTune.modified(), "single unsynced text ignored even with explicit output format");
        assertTrue(resOutTune.unsyncedSingleText, "unsyncedSingleText set with explicit output format");

        // 6. Single unsynced WORDBOX line at tick 0 (e.g. publisher credit with static CC 31 at tick 0, MENTREAS.MID pattern)
        byte[] singleWbUnsynced = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "(C) ED. MILANO PUBLISHING SRL"),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 0x00}),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 29}),
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(240, new byte[]{(byte) 0x80, 60, 0}),
                endOfTrack(0)
        ));
        MidiFixer.Result resWbAuto = MidiFixer.fixBytes(singleWbUnsynced, optAuto);
        assertTrue(resWbAuto.validMidi && !resWbAuto.modified(), "single unsynced WORDBOX line ignored in KEEP mode");
        assertTrue(resWbAuto.unsyncedSingleText, "unsyncedSingleText set for single unsynced WORDBOX");
        MidiFixer.Result resWbOut = MidiFixer.fixBytes(singleWbUnsynced, optOutTune);
        assertTrue(resWbOut.validMidi && !resWbOut.modified(), "single unsynced WORDBOX line ignored with explicit output format");
        assertTrue(resWbOut.unsyncedSingleText, "unsyncedSingleText set for single unsynced WORDBOX with explicit output");

        // 7. Single WORDBOX line WITH synced CC 31 syllables at tick > 0 must NOT be ignored
        byte[] singleWbSynced = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "Can ta re"),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 0x00}),
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 4}),
                rawEvent(240, new byte[]{(byte) 0xB0, 0x1F, 9}),
                endOfTrack(0)
        ));
        MidiFixer.Result resWbSynced = MidiFixer.fixBytes(singleWbSynced, optOutTune);
        assertTrue(resWbSynced.validMidi && resWbSynced.modified(), "synced WORDBOX line with CC 31 at tick > 0 is processed");
        assertTrue(!resWbSynced.unsyncedSingleText, "synced WORDBOX line not flagged unsyncedSingleText");

        // 8. Single unsynced 1-line FF 05 Lyric at tick 0 (notes start later) -> ignored
        byte[] singleLyricUnsynced = buildSmf(buildTrack(
                metaEvent(0, 0x05, "(C) ED. MILANO PUBLISHING SRL".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(240, new byte[]{(byte) 0x80, 60, 0}),
                endOfTrack(0)
        ));
        MidiFixer.Result resLyricUnsynced = MidiFixer.fixBytes(singleLyricUnsynced, optOutTune);
        assertTrue(resLyricUnsynced.validMidi && !resLyricUnsynced.modified(), "single unsynced Lyric at tick 0 ignored");
        assertTrue(resLyricUnsynced.unsyncedSingleText, "unsyncedSingleText set for single unsynced Lyric");

        // 9. Single WORDBOX syllable synced to a melody note at tick 0 -> NOT ignored
        byte[] singleWbTick0Note = buildSmf(buildTrack(
                wordBoxSysEx(0, 0x04, "Ciao"),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 0x00}),
                rawEvent(0, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 4}),
                rawEvent(240, new byte[]{(byte) 0x80, 60, 0}),
                endOfTrack(0)
        ));
        MidiFixer.Result resWbTick0Note = MidiFixer.fixBytes(singleWbTick0Note, optOutTune);
        assertTrue(resWbTick0Note.validMidi && resWbTick0Note.modified(), "1-syllable WORDBOX synced to note at tick 0 is processed");
        assertTrue(!resWbTick0Note.unsyncedSingleText, "1-syllable WORDBOX at tick 0 with note not flagged unsyncedSingleText");

        // 10. Single Solton Lyric line at tick 0 WITH timed CC 31 highlights -> NOT ignored
        byte[] singleSoltonTimed = buildSmf(buildTrack(
                metaEvent(0, 0x05, "<Ciao mondo".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(0, new byte[]{(byte) 0xB0, 0x1F, 5}),
                rawEvent(240, new byte[]{(byte) 0xB0, 0x1F, 10}),
                endOfTrack(0)
        ));
        MidiFixer.Result resSoltonTimed = MidiFixer.fixBytes(singleSoltonTimed, optOutTune);
        assertTrue(resSoltonTimed.validMidi && resSoltonTimed.modified(), "Solton Lyric with timed CC 31 is processed");
        assertTrue(!resSoltonTimed.unsyncedSingleText, "Solton Lyric with timed CC 31 not flagged unsyncedSingleText");

        // 11. Single Text lyric landing on a melody note at tick > 0 -> NOT ignored
        byte[] singleTextOnNote = buildSmf(buildTrack(
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),
                metaEvent(0, 0x01, "Ciao".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(240, new byte[]{(byte) 0x80, 60, 0}),
                endOfTrack(0)
        ));
        MidiFixer.Result resTextOnNote = MidiFixer.fixBytes(singleTextOnNote, optOutTune);
        assertTrue(resTextOnNote.validMidi && resTextOnNote.modified(), "single Text on melody note at tick > 0 is processed");
        assertTrue(!resTextOnNote.unsyncedSingleText, "single Text on melody note not flagged unsyncedSingleText");

        passed++;
        System.out.println("PASS: testSingleUnsyncedTextEventIgnored");
    }

    private static void testSplitAndMergeSyllablesEdits() throws Exception {
        byte[] smf = buildSmf(buildTrack(
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),
                metaEvent(0, 0x05, "cantare".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(240, new byte[]{(byte) 0x80, 60, 0}),
                rawEvent(240, new byte[]{(byte) 0x90, 64, 100}),
                rawEvent(240, new byte[]{(byte) 0x80, 64, 0}),
                endOfTrack(10)
        ));
        MidiFixer.PreviewData before = MidiFixer.buildPreview(smf, new MidiFixer.Options());
        assertEquals(1, before.beforeEvents.size(), "initial 1 lyric event");
        MidiFixer.PreviewEvent ev0 = before.beforeEvents.get(0);

        // 1. Split "cantare" at index 3 -> "can" @ 480 + "tare" @ 960
        List<MidiFixer.SyllableMove> splitMoves = new ArrayList<MidiFixer.SyllableMove>();
        splitMoves.add(new MidiFixer.SyllableMove(ev0.trackIndex, ev0.eventIndex, ev0.tick,
                MidiFixer.encodeEditedText("can")));
        List<MidiFixer.SyllableSpec> splitIns = new ArrayList<MidiFixer.SyllableSpec>();
        splitIns.add(new MidiFixer.SyllableSpec(ev0.trackIndex, 960L, MidiFixer.META_LYRIC,
                MidiFixer.encodeEditedText("tare")));
        byte[] afterSplit = MidiFixer.applySyllableEdits(smf, splitMoves, null, ev0.trackIndex, splitIns);
        MidiFixer.PreviewData splitPrev = MidiFixer.buildPreview(afterSplit, new MidiFixer.Options());
        assertEquals(2, splitPrev.beforeEvents.size(), "after split: 2 lyric events");
        assertEquals("can", MidiFixer.renderEventPayload(splitPrev.beforeEvents.get(0).payload, false), "left half text");
        assertEquals(480L, splitPrev.beforeEvents.get(0).tick, "left half tick");
        assertEquals("tare", MidiFixer.renderEventPayload(splitPrev.beforeEvents.get(1).payload, false), "right half text");
        assertEquals(960L, splitPrev.beforeEvents.get(1).tick, "right half tick");

        // 2. Merge right half ("tare") back into previous ("can") -> "cantare" @ 480
        MidiFixer.PreviewEvent s0 = splitPrev.beforeEvents.get(0);
        MidiFixer.PreviewEvent s1 = splitPrev.beforeEvents.get(1);
        List<MidiFixer.SyllableMove> mergeMoves = new ArrayList<MidiFixer.SyllableMove>();
        mergeMoves.add(new MidiFixer.SyllableMove(s0.trackIndex, s0.eventIndex, s0.tick,
                MidiFixer.encodeEditedText(MidiFixer.renderEventPayload(s0.payload, false)
                        + MidiFixer.renderEventPayload(s1.payload, false))));
        Set<Long> mergeDel = new LinkedHashSet<Long>();
        mergeDel.add(Long.valueOf((((long) s1.trackIndex) << 32) | (s1.eventIndex & 0xFFFFFFFFL)));
        byte[] afterMerge = MidiFixer.applySyllableEdits(afterSplit, mergeMoves, mergeDel, s0.trackIndex, null);
        MidiFixer.PreviewData mergePrev = MidiFixer.buildPreview(afterMerge, new MidiFixer.Options());
        assertEquals(1, mergePrev.beforeEvents.size(), "after merge: 1 lyric event");
        assertEquals("cantare", MidiFixer.renderEventPayload(mergePrev.beforeEvents.get(0).payload, false), "merged text restored");
        assertEquals(480L, mergePrev.beforeEvents.get(0).tick, "merged tick preserved");
        assertTrue(MidiSystem.getSequence(new ByteArrayInputStream(afterMerge)) != null, "valid SMF after split+merge");

        passed++;
        System.out.println("PASS: testSplitAndMergeSyllablesEdits");
    }

    private static void testGenericMidiEditorModel() throws Exception {
        // Build multi-channel SMF with Tempo (120 BPM = 500000 us), Piano (Ch 1), Drums (Ch 10), and chords
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x51, new byte[]{0x07, (byte) 0xA1, 0x20}), // 120 BPM
                metaEvent(0, 0x03, "Piano Track".getBytes(StandardCharsets.ISO_8859_1)),
                rawEvent(0, new byte[]{(byte) 0xC0, 0}),                  // Ch 1 Acoustic Grand Piano
                rawEvent(0, new byte[]{(byte) 0xB0, 7, 100}),             // Ch 1 Vol 100
                rawEvent(0, new byte[]{(byte) 0xB0, 10, 64}),             // Ch 1 Pan 64
                metaEvent(0, 0x01, "%D/F#".getBytes(StandardCharsets.ISO_8859_1)),
                wordBoxSysEx(0, 0x01, "Am7"),
                rawEvent(480, new byte[]{(byte) 0x90, 60, 100}),          // Ch 1 C4
                rawEvent(0, new byte[]{(byte) 0x99, 36, 110}),            // Ch 10 Bass Drum
                rawEvent(240, new byte[]{(byte) 0x80, 60, 0}),
                rawEvent(0, new byte[]{(byte) 0x89, 36, 0}),
                endOfTrack(0)
        ));

        // 1. Parse & analyze channels
        MidiEditorModel m = MidiEditorModel.parse(smf);
        assertEquals(0, m.getSmfFormat(), "editor model format 0");
        assertEquals(1, m.getTrackCount(), "editor model 1 track");
        assertTrue(Math.abs(m.getInitialBpm() - 120.0) < 0.05, "initial BPM 120");
        List<MidiEditorModel.ChannelSummary> chs = m.analyzeChannels();
        assertTrue(chs.get(0).active && chs.get(0).noteCount == 1, "Ch 1 active with 1 note");
        assertTrue(chs.get(9).active && chs.get(9).noteCount == 1, "Ch 10 drums active with 1 note");
        assertEquals(100, chs.get(0).volume, "Ch 1 initial volume 100");
        assertEquals(64, chs.get(0).pan, "Ch 1 initial pan 64");

        // 2. Apply mixer changes (PC=25 steel guitar, Vol=120, Pan=30, Reverb=80, Chorus=20, Transpose=+2)
        m.applyChannelSettings(0, 25, 120, 30, 80, 20, 2);
        m.applyChannelSettings(9, 0, 110, 64, 0, 0, 5); // transpose must be ignored on Ch 10 drums
        List<MidiEditorModel.ChannelSummary> chs2 = m.analyzeChannels();
        assertEquals(25, chs2.get(0).program, "Ch 1 updated program 25");
        assertEquals(120, chs2.get(0).volume, "Ch 1 updated volume 120");
        assertEquals(30, chs2.get(0).pan, "Ch 1 updated pan 30");
        assertEquals(80, chs2.get(0).reverb, "Ch 1 inserted reverb 80");
        assertEquals(20, chs2.get(0).chorus, "Ch 1 inserted chorus 20");

        // Verify Ch 1 note transposed 60 -> 62, Ch 10 drum stayed 36
        int ch1Note = -1;
        int ch10Note = -1;
        for (MidiEditorModel.MidiEventItem ev : m.getAllEvents()) {
            if (ev.getKind() == MidiEditorModel.EventKind.NOTE_ON) {
                if (ev.getChannel() == 0) ch1Note = ev.data1;
                if (ev.getChannel() == 9) ch10Note = ev.data1;
            }
        }
        assertEquals(62, ch1Note, "Ch 1 note transposed +2 to D4 (62)");
        assertEquals(36, ch10Note, "Ch 10 drum note untouched (36)");

        // 3. Tempo scaling 120 -> 150 BPM
        m.scaleAllTempos(150.0 / 120.0);
        assertTrue(Math.abs(m.getInitialBpm() - 150.0) < 0.1, "tempo scaled to 150 BPM");

        // 4. Chords detection, transpose, add, and format conversion
        List<MidiEditorModel.MidiEventItem> chords = m.getChordEvents();
        assertEquals(2, chords.size(), "2 chords detected (%D/F# and WORDBOX Am7)");
        int trCount = m.transposeAllChords(2, false);
        assertEquals(2, trCount, "both chords transposed +2");
        assertEquals("E/G#", MidiEditorModel.getChordText(chords.get(0)), "D/F# +2 -> E/G#");
        assertEquals("Bm7", MidiEditorModel.getChordText(chords.get(1)), "Am7 +2 -> Bm7");
        assertEquals("Db", MidiEditorModel.transposeChordSymbol("C", 1, true), "flat preference C +1 -> Db");
        m.addChordEvent(0, 480L, "G7/B", MidiEditorModel.ChordFormat.TEXT_META);
        assertEquals(3, m.getChordEvents().size(), "3 chords after add");
        m.convertAllChordsFormat(MidiEditorModel.ChordFormat.WORDBOX_SYSEX);
        for (MidiEditorModel.MidiEventItem cEv : m.getChordEvents()) {
            assertTrue(MidiEditorModel.isWordBoxChordEvent(cEv), "all chords converted to WORDBOX SysEx");
        }

        // 5. Remove muted channel (mute Ch 10)
        boolean[] muted = new boolean[16];
        muted[9] = true;
        int removed = m.removeMutedChannels(muted, new boolean[16]);
        assertTrue(removed >= 2, "removed muted Ch 10 events");
        assertTrue(!m.analyzeChannels().get(9).active, "Ch 10 no longer active after removal");

        // 6. Round-trip serialization produces valid playable SMF
        byte[] outSmf = m.toFileBytes();
        assertTrue(MidiSystem.getSequence(new ByteArrayInputStream(outSmf)) != null, "serialized SMF valid for MidiSystem");
        MidiEditorModel reparsed = MidiEditorModel.parse(outSmf);
        assertEquals(25, reparsed.analyzeChannels().get(0).program, "reparsed program preserved");
        assertEquals(3, reparsed.getChordEvents().size(), "reparsed 3 WORDBOX chords preserved");
        assertTrue(Math.abs(reparsed.getInitialBpm() - 150.0) < 0.1, "reparsed 150 BPM preserved");

        // 7. RIFF-MIDI wrapper round-trip preservation
        ByteArrayOutputStream rmiBuf = new ByteArrayOutputStream();
        int pad = smf.length & 1;
        int riffSize = 4 + 8 + smf.length + pad;
        rmiBuf.write(new byte[]{'R', 'I', 'F', 'F'});
        rmiBuf.write(new byte[]{(byte) (riffSize & 0xFF), (byte) ((riffSize >> 8) & 0xFF),
                (byte) ((riffSize >> 16) & 0xFF), (byte) ((riffSize >> 24) & 0xFF)});
        rmiBuf.write(new byte[]{'R', 'M', 'I', 'D', 'd', 'a', 't', 'a'});
        rmiBuf.write(new byte[]{(byte) (smf.length & 0xFF), (byte) ((smf.length >> 8) & 0xFF),
                (byte) ((smf.length >> 16) & 0xFF), (byte) ((smf.length >> 24) & 0xFF)});
        rmiBuf.write(smf);
        if (pad != 0) rmiBuf.write(0);
        byte[] rmi = rmiBuf.toByteArray();
        MidiEditorModel rmiModel = MidiEditorModel.parse(rmi);
        assertTrue(rmiModel.isRiffMidi(), "RIFF-MIDI detected");
        byte[] rmiOut = rmiModel.toFileBytes();
        assertTrue(rmiOut.length > 28 && rmiOut[0] == 'R' && rmiOut[1] == 'I' && rmiOut[8] == 'R' && rmiOut[9] == 'M',
                "RIFF-MIDI header preserved on output");
        assertTrue(MidiFixer.fixBytes(rmiOut, new MidiFixer.Options()).validMidi, "RIFF-MIDI output valid in MidiFixer");

        // 8. Regression checks: partial mixer edit, ancillary chunk before MTrk, late ticks > 28-bit, Lyric/ambiguous Text chords
        MidiEditorModel partial = MidiEditorModel.parse(smf);
        partial.applyChannelSettings(0, -1, -1, -1, -1, -1, 1); // transpose only: must not add Reverb/Chorus
        assertTrue(!partial.analyzeChannels().get(0).hasReverb, "transpose-only does not insert Reverb CC");
        assertTrue(!partial.analyzeChannels().get(0).hasChorus, "transpose-only does not insert Chorus CC");

        partial.addChordEvent(0, 120L, "A", MidiEditorModel.ChordFormat.TEXT_META);
        partial.addChordEvent(0, 240L, "Am", MidiEditorModel.ChordFormat.LYRIC_META);
        MidiEditorModel partialReparsed = MidiEditorModel.parse(partial.toFileBytes());
        assertEquals(4, partialReparsed.getChordEvents().size(), "ambiguous Text ('A') and Lyric ('Am') chords survive save");

        // Ancillary non-MTrk chunk preceding MTrk must not hide the MTrk
        ByteArrayOutputStream anc = new ByteArrayOutputStream();
        anc.write(smf, 0, 14); // MThd
        anc.write(new byte[]{'X', 'F', 'I', 'H', 0, 0, 0, 4, 1, 2, 3, 4}); // ancillary chunk
        anc.write(smf, 14, smf.length - 14); // MTrk
        MidiEditorModel ancModel = MidiEditorModel.parse(anc.toByteArray());
        assertEquals(1, ancModel.getTrackCount(), "MTrk after ancillary chunk parsed");
        assertTrue(ancModel.analyzeChannels().get(0).active, "channel events in MTrk after ancillary chunk preserved");
        MidiEditorModel ancReparsed = MidiEditorModel.parse(ancModel.toFileBytes());
        assertEquals(1, ancReparsed.getTrackCount(), "ancillary + MTrk survives round-trip");

        // Late ticks exceeding 28-bit absolute value must not collapse onto one tick
        MidiEditorModel late = MidiEditorModel.parse(smf);
        MidiEditorModel.MidiEventItem e1 = new MidiEditorModel.MidiEventItem();
        e1.trackIndex = 0; e1.tick = 0x0FFFFFF0L; e1.status = 0x90; e1.data1 = 60; e1.data2 = 80;
        late.addEvent(e1);
        MidiEditorModel.MidiEventItem e2 = new MidiEditorModel.MidiEventItem();
        e2.trackIndex = 0; e2.tick = 0x10000100L; e2.status = 0x80; e2.data1 = 60; e2.data2 = 0;
        late.addEvent(e2);
        MidiEditorModel lateReparsed = MidiEditorModel.parse(late.toFileBytes());
        assertTrue(lateReparsed.getMaxTick() == 0x10000100L, "late absolute tick past 28-bit preserved without collapse");

        // Note On / Note Off pairing & duration editing
        MidiEditorModel noteModel = MidiEditorModel.parse(smf);
        MidiEditorModel.MidiEventItem addedNote = noteModel.addNoteWithDuration(0, 1000L, 2, 61, 95, 360L);
        java.util.Map<Long, MidiEditorModel.MidiEventItem> noteOffMap = noteModel.buildNoteOffMap();
        assertEquals(360L, MidiEditorModel.getNoteDurationTicks(addedNote, noteOffMap),
                "addNoteWithDuration pairs Note Off at tick+duration");
        assertEquals("C#4, vel=95", addedNote.formatDataSummary(),
                "Note summary shows note name C#4 without raw number");
        MidiEditorModel.MidiEventItem pairedOff = noteOffMap.get(Long.valueOf(addedNote.id));
        noteModel.updateNoteWithDuration(addedNote, pairedOff, 0, 1200L, 3, 64, 110, 480L);
        java.util.Map<Long, MidiEditorModel.MidiEventItem> updatedMap = noteModel.buildNoteOffMap();
        assertEquals(480L, MidiEditorModel.getNoteDurationTicks(addedNote, updatedMap),
                "updateNoteWithDuration updates paired Note Off tick and channel/pitch");
        assertEquals("E4, vel=110", addedNote.formatDataSummary(),
                "updated note shows E4");

        // Channel remapping: move to empty channel, swap active channels, merge, and Meta 0x20 prefix
        MidiEditorModel remapModel = MidiEditorModel.parse(smf);
        MidiEditorModel.MidiEventItem chPrefix = new MidiEditorModel.MidiEventItem();
        chPrefix.trackIndex = 0; chPrefix.tick = 0L; chPrefix.status = 0xFF;
        chPrefix.metaType = 0x20; chPrefix.payload = new byte[]{0x00};
        remapModel.addEvent(chPrefix);
        remapModel.addNoteWithDuration(0, 0L, 4, 55, 90, 240L); // Ch 5 (0-based 4)
        int moved = remapModel.remapChannel(0, 5, false); // Ch 1 -> Ch 6 (empty)
        assertTrue(moved > 0, "remapChannel moves Ch 1 events to empty Ch 6");
        List<MidiEditorModel.ChannelSummary> afterMove = remapModel.analyzeChannels();
        assertTrue(!afterMove.get(0).active && afterMove.get(5).active,
                "Ch 1 is now empty and Ch 6 is active");
        assertEquals(5, chPrefix.payload[0] & 0x0F, "Meta 0x20 MIDI Channel Prefix updated to Ch 6");
        int ch6NotesBeforeSwap = afterMove.get(5).noteCount;
        int ch5NotesBeforeSwap = afterMove.get(4).noteCount;
        int swapped = remapModel.remapChannel(5, 4, true); // Swap Ch 6 <-> Ch 5
        assertTrue(swapped > 0, "remapChannel swaps Ch 6 and Ch 5");
        MidiEditorModel swapReparsed = MidiEditorModel.parse(remapModel.toFileBytes());
        List<MidiEditorModel.ChannelSummary> afterSwap = swapReparsed.analyzeChannels();
        assertEquals(ch6NotesBeforeSwap, afterSwap.get(4).noteCount, "Ch 5 received Ch 6 notes after swap");
        assertEquals(ch5NotesBeforeSwap, afterSwap.get(5).noteCount, "Ch 6 received Ch 5 notes after swap");
        int merged = swapReparsed.remapChannel(5, 4, false); // Merge Ch 6 into Ch 5
        assertTrue(merged > 0, "remapChannel merges Ch 6 into Ch 5");
        List<MidiEditorModel.ChannelSummary> afterMerge = swapReparsed.analyzeChannels();
        assertTrue(!afterMerge.get(5).active, "Ch 6 empty after merge");
        assertEquals(ch6NotesBeforeSwap + ch5NotesBeforeSwap, afterMerge.get(4).noteCount,
                "Ch 5 holds combined notes after merge");

        passed++;
        System.out.println("PASS: testGenericMidiEditorModel");
    }

    private static void testChordEditorGridAndBarSheetImportExport() throws Exception {
        // 4/4 SMF at PPQ=480 (1 measure = 1920 ticks, 1 beat = 480 ticks)
        byte[] smf = buildSmf(buildTrack(
                metaEvent(0, 0x58, new byte[]{4, 2, 24, 8}),
                rawEvent(0, new byte[]{(byte) 0x90, 60, 100}),
                rawEvent(7680, new byte[]{(byte) 0x80, 60, 0}),
                endOfTrack(0)
        ));

        MidiEditorModel m = MidiEditorModel.parse(smf);
        MidiEditorModel.TimeSigMap tsm = m.buildTimeSigMap();
        long ppq = tsm.getPpq();
        long bar = ppq * 4L;

        // 1. Verify snap grid 1/1, 1/2, 1/4, 1/8, 1/16
        assertEquals(0L, tsm.snapTickToGrid(bar / 4, MidiEditorModel.GridDivision.WHOLE), "1/1 snap -> 0");
        assertEquals(bar, tsm.snapTickToGrid((bar * 3) / 4, MidiEditorModel.GridDivision.WHOLE), "1/1 snap -> bar 2");
        assertEquals(bar / 2, tsm.snapTickToGrid(bar / 2 - ppq / 4, MidiEditorModel.GridDivision.HALF), "1/2 snap -> half bar");
        assertEquals(ppq, tsm.snapTickToGrid(ppq + ppq / 10, MidiEditorModel.GridDivision.QUARTER), "1/4 snap -> beat 2");
        assertEquals(ppq / 2, tsm.snapTickToGrid(ppq / 2 - ppq / 12, MidiEditorModel.GridDivision.EIGHTH), "1/8 snap");
        assertEquals(ppq / 4, tsm.snapTickToGrid(ppq / 4 - ppq / 20, MidiEditorModel.GridDivision.SIXTEENTH), "1/16 snap");

        // 2. Import exact user format: | Cm Fm | G7 Cm Fm D7 | | NoChords |
        MidiEditorModel.ChordSheetImportResult r = m.importChordSheet(
                "| Cm Fm | G7 Cm Fm D7 | | NoChords |", 1,
                MidiEditorModel.ChordFormat.TEXT_META, 0, true);
        assertEquals(4, r.measuresParsed, "4 measures parsed");
        assertEquals(7, r.chordsAdded, "7 chords added (incl. NoChords)");

        List<MidiEditorModel.MidiEventItem> chs = m.getChordEvents();
        assertEquals(7, chs.size(), "7 chord events in model");
        assertEquals("Cm", MidiEditorModel.getChordText(chs.get(0)), "bar1 beat1 = Cm");
        assertEquals(0L, chs.get(0).tick, "bar1 beat1 tick = 0");
        assertEquals("Fm", MidiEditorModel.getChordText(chs.get(1)), "bar1 beat3 = Fm");
        assertEquals(bar / 2, chs.get(1).tick, "bar1 beat3 tick = bar/2");
        assertEquals("G7", MidiEditorModel.getChordText(chs.get(2)), "bar2 beat1 = G7");
        assertEquals(bar, chs.get(2).tick, "bar2 beat1 tick = bar");
        assertEquals("Cm", MidiEditorModel.getChordText(chs.get(3)), "bar2 beat2 = Cm");
        assertEquals(bar + ppq, chs.get(3).tick, "bar2 beat2 tick");
        assertEquals("Fm", MidiEditorModel.getChordText(chs.get(4)), "bar2 beat3 = Fm");
        assertEquals(bar + 2 * ppq, chs.get(4).tick, "bar2 beat3 tick");
        assertEquals("D7", MidiEditorModel.getChordText(chs.get(5)), "bar2 beat4 = D7");
        assertEquals(bar + 3 * ppq, chs.get(5).tick, "bar2 beat4 tick");
        // Bar 3 is empty
        assertEquals("NoChords", MidiEditorModel.getChordText(chs.get(6)), "bar4 beat1 = NoChords");
        assertEquals(bar * 3, chs.get(6).tick, "bar4 beat1 tick = 3*bar");

        // 3. Export -> round-trip check
        String exported = m.exportChordSheet(4);
        assertEquals("| Cm Fm | G7 Cm Fm D7 |  | NoChords |", exported, "exported chord sheet matches bar format");

        // 4. Round-trip serialization preserves NoChords & all chords
        MidiEditorModel reparsed = MidiEditorModel.parse(m.toFileBytes());
        assertEquals(7, reparsed.getChordEvents().size(), "all 7 chords incl. NoChords survive SMF round-trip");

        // 5. Transpose leaves NoChords untouched
        reparsed.transposeAllChords(2, false);
        List<MidiEditorModel.MidiEventItem> tr = reparsed.getChordEvents();
        assertEquals("Dm", MidiEditorModel.getChordText(tr.get(0)), "Cm +2 -> Dm");
        assertEquals("NoChords", MidiEditorModel.getChordText(tr.get(6)), "NoChords untouched by transpose");

        // 6. Skip-beat '-' placeholder round-trip: | C - - G7 |
        MidiEditorModel mSkip = MidiEditorModel.parse(smf);
        mSkip.importChordSheet("| C - - G7 |", 1, MidiEditorModel.ChordFormat.WORDBOX_SYSEX, 0, true);
        List<MidiEditorModel.MidiEventItem> skipChs = mSkip.getChordEvents();
        assertEquals(2, skipChs.size(), "2 chords with '-' skip placeholders");
        assertEquals(0L, skipChs.get(0).tick, "C on beat 1 (tick 0)");
        assertEquals(3 * ppq, skipChs.get(1).tick, "G7 on beat 4 (3*ppq)");
        assertEquals("| C - - G7 |", mSkip.exportChordSheet(4), "skip-beat sheet round-trips");

        // 7. 3/4 time signature + triplet snap support (1/2T, 1/4T, 1/8T, 1/16T)
        byte[] smf34 = buildSmf(buildTrack(
                metaEvent(0, 0x58, new byte[]{3, 2, 24, 8}),
                endOfTrack(0)
        ));
        MidiEditorModel m34 = MidiEditorModel.parse(smf34);
        m34.importChordSheet("| Am | E7 |", 1, MidiEditorModel.ChordFormat.TEXT_META, 0, true);
        assertEquals(3 * ppq, m34.getChordEvents().get(1).tick, "bar2 in 3/4 starts at 3*ppq");
        MidiEditorModel.TimeSigMap tsm34 = m34.buildTimeSigMap();
        long eighthTriplet = Math.round(ppq / 3.0);
        assertEquals(eighthTriplet, tsm34.snapTickToGrid(eighthTriplet + 2, MidiEditorModel.GridDivision.EIGHTH_TRIPLET),
                "1/8T triplet snap in 3/4");
        assertEquals(Math.round((ppq * 2.0) / 3.0), tsm34.snapTickToGrid(Math.round((ppq * 2.0) / 3.0) - 2,
                MidiEditorModel.GridDivision.QUARTER_TRIPLET), "1/4T triplet snap in 3/4");

        // 8. Compound meters (6/8, 12/8) with 3/8 dotted-quarter beat snap & non-divisible PPQ
        byte[] smf68 = buildSmf(buildTrack(
                metaEvent(0, 0x58, new byte[]{6, 3, 24, 8}), // 6/8
                endOfTrack(0)
        ));
        MidiEditorModel m68 = MidiEditorModel.parse(smf68);
        MidiEditorModel.TimeSigMap tsm68 = m68.buildTimeSigMap();
        MidiEditorModel.MeasureInfo bar1_68 = tsm68.getMeasure(1);
        assertTrue(bar1_68.isCompoundMeter(), "6/8 recognized as compound meter");
        assertEquals(ppq * 3L, bar1_68.lengthTicks, "6/8 bar = 3 quarters");
        assertEquals(Math.round(ppq * 1.5), tsm68.snapTickToGrid(Math.round(ppq * 1.5) + 5,
                MidiEditorModel.GridDivision.DOTTED_QUARTER), "3/8 compound beat snap in 6/8");

        byte[] smf128 = buildSmf(buildTrack(
                metaEvent(0, 0x58, new byte[]{12, 3, 24, 8}), // 12/8
                endOfTrack(0)
        ));
        MidiEditorModel m128 = MidiEditorModel.parse(smf128);
        MidiEditorModel.TimeSigMap tsm128 = m128.buildTimeSigMap();
        assertTrue(tsm128.getMeasure(1).isCompoundMeter(), "12/8 recognized as compound meter");
        assertEquals(ppq * 6L, tsm128.getMeasure(1).lengthTicks, "12/8 bar = 6 quarters");
        assertEquals(Math.round(ppq * 4.5), tsm128.snapTickToGrid(Math.round(ppq * 4.5) - 5,
                MidiEditorModel.GridDivision.DOTTED_QUARTER), "4th compound beat in 12/8");

        // 9. Empty/comment-only import with replaceExisting=true does not erase existing chords
        MidiEditorModel.ChordSheetImportResult emptyRes = m.importChordSheet(
                "# only comments\n// nothing here\n   ", 1,
                MidiEditorModel.ChordFormat.TEXT_META, 0, true);
        assertEquals(0, emptyRes.measuresParsed, "comment-only import parses 0 measures");
        assertEquals(7, m.getChordEvents().size(), "existing chords preserved on empty import");

        // 10. 5/4 lone beat-2 chord export/reimport preserves beat 2
        byte[] smf54 = buildSmf(buildTrack(
                metaEvent(0, 0x58, new byte[]{5, 2, 24, 8}), // 5/4
                endOfTrack(0)
        ));
        MidiEditorModel m54 = MidiEditorModel.parse(smf54);
        m54.addChordEvent(0, ppq, "Dm7", MidiEditorModel.ChordFormat.TEXT_META);
        String exp54 = m54.exportChordSheet(4);
        assertEquals("| - Dm7 - - - |", exp54, "5/4 beat-2 chord exports with 5 slots");
        MidiEditorModel m54Re = MidiEditorModel.parse(smf54);
        m54Re.importChordSheet(exp54, 1, MidiEditorModel.ChordFormat.TEXT_META, 0, true);
        assertEquals(ppq, m54Re.getChordEvents().get(0).tick, "5/4 beat-2 chord reimports at beat 2");

        // 11. Spaced chord symbol ('C / G') survives export -> reimport
        MidiEditorModel mSp = MidiEditorModel.parse(smf);
        mSp.addChordEvent(0, 0L, "C / G", MidiEditorModel.ChordFormat.TEXT_META);
        String expSp = mSp.exportChordSheet(4);
        MidiEditorModel mSpRe = MidiEditorModel.parse(smf);
        mSpRe.importChordSheet(expSp, 1, MidiEditorModel.ChordFormat.TEXT_META, 0, true);
        assertEquals("C / G", MidiEditorModel.getChordText(mSpRe.getChordEvents().get(0)),
                "spaced chord decoded cleanly on reimport");

        // 12. Mid-bar meter change truncates bar cleanly at change tick
        byte[] smfMidChange = buildSmf(buildTrack(
                metaEvent(0, 0x58, new byte[]{4, 2, 24, 8}),
                metaEvent((int) (ppq * 2), 0x58, new byte[]{3, 2, 24, 8}),
                endOfTrack(0)
        ));
        MidiEditorModel mMid = MidiEditorModel.parse(smfMidChange);
        MidiEditorModel.TimeSigMap tsmMid = mMid.buildTimeSigMap();
        MidiEditorModel.MeasureInfo midM1 = tsmMid.getMeasure(1);
        MidiEditorModel.MeasureInfo midM2 = tsmMid.getMeasure(2);
        assertEquals(ppq * 2L, midM1.lengthTicks, "bar 1 truncated at mid-bar meter change");
        assertEquals(ppq * 2L, midM2.startTick, "bar 2 starts at mid-bar meter change tick");
        assertEquals(3, midM2.numerator, "bar 2 uses new 3/4 meter");
        assertEquals(2, midM1.effectiveBeatCount(), "shortened bar 1 exposes only 2 effective beats");

        // 13. Odd PPQ (99) in 6/8 has exact bar length without drift (99 * 3 = 297)
        List<MidiEditorModel.MidiEventItem> oddTsEvents = new ArrayList<MidiEditorModel.MidiEventItem>();
        MidiEditorModel.MidiEventItem ts68 = new MidiEditorModel.MidiEventItem();
        ts68.tick = 0L; ts68.status = 0xFF; ts68.metaType = 0x58;
        ts68.payload = new byte[]{6, 3, 24, 8};
        oddTsEvents.add(ts68);
        MidiEditorModel.TimeSigMap oddTsm = new MidiEditorModel.TimeSigMap(99, oddTsEvents);
        assertEquals(297L, oddTsm.getMeasure(1).lengthTicks, "6/8 bar at PPQ=99 is exact 297 ticks");
        assertEquals(594L, oddTsm.getMeasure(3).startTick, "6/8 bar 3 at PPQ=99 has zero drift");

        // 14. Snap near shortened bar end chooses closer meter-change barline
        List<MidiEditorModel.MidiEventItem> shortTs = new ArrayList<MidiEditorModel.MidiEventItem>();
        MidiEditorModel.MidiEventItem ts44 = new MidiEditorModel.MidiEventItem();
        ts44.tick = 0L; ts44.status = 0xFF; ts44.metaType = 0x58; ts44.payload = new byte[]{4, 2, 24, 8};
        MidiEditorModel.MidiEventItem tsCut = new MidiEditorModel.MidiEventItem();
        tsCut.tick = 600L; tsCut.status = 0xFF; tsCut.metaType = 0x58; tsCut.payload = new byte[]{3, 2, 24, 8};
        shortTs.add(ts44); shortTs.add(tsCut);
        MidiEditorModel.TimeSigMap cutTsm = new MidiEditorModel.TimeSigMap(480, shortTs);
        assertEquals(600L, cutTsm.snapTickToGrid(580L, MidiEditorModel.GridDivision.QUARTER),
                "tick 580 snaps to closer shortened barline 600 rather than 480");

        // 15. Literal underscore in chord name survives export -> reimport
        MidiEditorModel mUnd = MidiEditorModel.parse(smf);
        mUnd.addChordEvent(0, 0L, "C_maj", MidiEditorModel.ChordFormat.WORDBOX_SYSEX);
        String expUnd = mUnd.exportChordSheet(4);
        MidiEditorModel mUndRe = MidiEditorModel.parse(smf);
        mUndRe.importChordSheet(expUnd, 1, MidiEditorModel.ChordFormat.WORDBOX_SYSEX, 0, true);
        assertEquals("C_maj", MidiEditorModel.getChordText(mUndRe.getChordEvents().get(0)),
                "literal underscore preserved through export/import");

        // 16. Group drag (Ctrl = following, Ctrl+Shift = all, clamped at tick 0) in Chord & Lyric editors
        MidiEditorModel mDrag = MidiEditorModel.parse(smf);
        mDrag.addChordEvent(0, 200L, "C", MidiEditorModel.ChordFormat.TEXT_META);
        mDrag.addChordEvent(0, 500L, "F", MidiEditorModel.ChordFormat.TEXT_META);
        mDrag.addChordEvent(0, 900L, "G7", MidiEditorModel.ChordFormat.TEXT_META);
        List<MidiEditorModel.MidiEventItem> dragChords = mDrag.getChordEvents();
        // Ctrl+drag on middle chord (500 -> 620, +120): moves index 1 & 2, leaves index 0 at 200
        int movedFollow = ChordEditorDialog.applyGroupDrag(dragChords, 1, 620L, ChordEditorDialog.DRAG_MODE_FOLLOWING);
        assertEquals(2, movedFollow, "Ctrl+drag moves anchor and following chords only");
        assertEquals(200L, dragChords.get(0).tick, "Ctrl+drag keeps previous chord untouched");
        assertEquals(620L, dragChords.get(1).tick, "Ctrl+drag moves anchor chord by +120");
        assertEquals(1020L, dragChords.get(2).tick, "Ctrl+drag moves following chord by +120");
        // Ctrl+Shift+drag left past 0 (620 -> 100, raw -520, clamped to -200 because first chord is at 200)
        int movedAll = ChordEditorDialog.applyGroupDrag(dragChords, 1, 100L, ChordEditorDialog.DRAG_MODE_ALL);
        assertEquals(3, movedAll, "Ctrl+Shift+drag moves all chords");
        assertEquals(0L, dragChords.get(0).tick, "Ctrl+Shift+drag clamps earliest chord at tick 0");
        assertEquals(420L, dragChords.get(1).tick, "Ctrl+Shift+drag preserves relative spacing for anchor");
        assertEquals(820L, dragChords.get(2).tick, "Ctrl+Shift+drag preserves relative spacing for following");

        // Same group-drag verification for SyllableNoteEditorDialog
        List<SyllableNoteEditorDialog.SyllableRow> sylRows = new ArrayList<SyllableNoteEditorDialog.SyllableRow>();
        sylRows.add(new SyllableNoteEditorDialog.SyllableRow(0, 100L, "A", false));
        sylRows.add(new SyllableNoteEditorDialog.SyllableRow(0, 400L, "B", false));
        sylRows.add(new SyllableNoteEditorDialog.SyllableRow(0, 700L, "C", false));
        long[] snap = new long[]{100L, 400L, 700L};
        long dFollow = SyllableNoteEditorDialog.shiftSyllableTicksFromSnapshot(
                sylRows, snap, 1, 550L, SyllableNoteEditorDialog.DRAG_MODE_FOLLOWING);
        assertEquals(150L, dFollow, "Lyric Ctrl+drag delta is +150");
        assertEquals(100L, sylRows.get(0).tick, "Lyric Ctrl+drag leaves previous syllable untouched");
        assertEquals(550L, sylRows.get(1).tick, "Lyric Ctrl+drag moves anchor syllable by +150");
        assertEquals(850L, sylRows.get(2).tick, "Lyric Ctrl+drag moves following syllable by +150");
        long dAll = SyllableNoteEditorDialog.shiftSyllableTicksFromSnapshot(
                sylRows, snap, 1, 0L, SyllableNoteEditorDialog.DRAG_MODE_ALL);
        assertEquals(-100L, dAll, "Lyric Ctrl+Shift+drag clamps delta at -100 to keep tick >= 0");
        assertEquals(0L, sylRows.get(0).tick, "Lyric Ctrl+Shift+drag moves first syllable to 0");
        assertEquals(300L, sylRows.get(1).tick, "Lyric Ctrl+Shift+drag preserves anchor offset");
        assertEquals(600L, sylRows.get(2).tick, "Lyric Ctrl+Shift+drag preserves following offset");

        passed++;
        System.out.println("PASS: testChordEditorGridAndBarSheetImportExport");
    }

    private static void testImportPipeSyllablesAndBracketChords() throws Exception {
        // 1. Standard '|' syllabification with [Chord] before syllables and at '|' boundaries
        String txt = "[C]Nel |blu |di|pin|to |di |[Am]blu\n[F]fe|li|ce |[G7]di |sta|re |las|[C]su";
        SyllableNoteEditorDialog.ImportedLyricsAndChords parsed =
                SyllableNoteEditorDialog.parseImportedLyricsAndChords(txt);
        assertEquals(15, parsed.syllables.size(), "pipe-syllabified text produces 15 syllables");
        assertEquals("Nel ", parsed.syllables.get(0), "syl 0");
        assertEquals("blu ", parsed.syllables.get(1), "syl 1");
        assertEquals("di", parsed.syllables.get(2), "syl 2");
        assertEquals("pin", parsed.syllables.get(3), "syl 3");
        assertEquals("to ", parsed.syllables.get(4), "syl 4");
        assertEquals("blu", parsed.syllables.get(6), "syl 6");
        assertEquals("\nfe", parsed.syllables.get(7), "syl 7 starts new line with \\n");
        assertEquals("las", parsed.syllables.get(13), "syl 13 before '|'");
        assertEquals("su", parsed.syllables.get(14), "syl 14 after '|'");

        assertEquals(5, parsed.chords.size(), "5 bracket chords extracted");
        assertEquals("C", parsed.chords.get(0).chord, "chord 0 is C");
        assertEquals(0, parsed.chords.get(0).syllableIndex, "C anchored to syl 0");
        assertEquals("Am", parsed.chords.get(1).chord, "chord 1 is Am");
        assertEquals(6, parsed.chords.get(1).syllableIndex, "Am anchored to 'blu' (syl 6)");
        assertEquals("F", parsed.chords.get(2).chord, "chord 2 is F");
        assertEquals(7, parsed.chords.get(2).syllableIndex, "F anchored to '\\nfe' (syl 7)");
        assertEquals("G7", parsed.chords.get(3).chord, "chord 3 is G7");
        assertEquals(10, parsed.chords.get(3).syllableIndex, "G7 anchored to 'di ' (syl 10)");
        assertEquals("C", parsed.chords.get(4).chord, "chord 4 is C");
        assertEquals(14, parsed.chords.get(4).syllableIndex, "C anchored to 'su' (syl 14)");

        // 2. Chord right before '|' (las[C/G]|su) also anchors to 'su', and literal '_' is NOT split
        SyllableNoteEditorDialog.ImportedLyricsAndChords beforePipe =
                SyllableNoteEditorDialog.parseImportedLyricsAndChords("las[C/G]|su_1");
        assertEquals(2, beforePipe.syllables.size(), "las[C/G]|su_1 splits into 2 syllables on '|'");
        assertEquals("las", beforePipe.syllables.get(0), "first syllable las");
        assertEquals("su_1", beforePipe.syllables.get(1), "literal '_' preserved without splitting");
        assertEquals(1, beforePipe.chords.size(), "1 slash chord extracted");
        assertEquals("C/G", beforePipe.chords.get(0).chord, "slash chord preserved");
        assertEquals(1, beforePipe.chords.get(0).syllableIndex, "C/G anchored to 'su_1'");

        // 3. Intro chord line, mid-syllable chord, trailing end-of-line chord, NoChords, and non-chord bracket
        String complex = "[C] [Am]\n[NoChords]a[G7]mo|re [F]\n[Ritornello]\n[Dm7]can|ta";
        SyllableNoteEditorDialog.ImportedLyricsAndChords cp =
                SyllableNoteEditorDialog.parseImportedLyricsAndChords(complex);
        // Syllables: "amo", "re", "\n[Ritornello]", "\ncan", "ta"
        assertEquals(5, cp.syllables.size(), "non-chord [Ritornello] stays text, 5 syllables total");
        assertEquals(6, cp.chords.size(), "6 valid chords (2 intro + NoChords + G7 + F + Dm7)");
        assertEquals(-1, cp.chords.get(0).syllableIndex, "intro chord C has syllableIndex -1");
        assertEquals(-1, cp.chords.get(1).syllableIndex, "intro chord Am has syllableIndex -1");
        assertEquals("NoChords", cp.chords.get(2).chord, "NoChords recognized");
        assertEquals(0, cp.chords.get(2).syllableIndex, "NoChords at syl 0");
        assertEquals("G7", cp.chords.get(3).chord, "mid-syllable G7 extracted");
        assertEquals(0, cp.chords.get(3).syllableIndex, "mid-syllable G7 anchored to syl 0");
        assertTrue(cp.chords.get(3).positionOffset > 0.0 && cp.chords.get(3).positionOffset < 1.0,
                "mid-syllable G7 has fractional offset");
        assertEquals("F", cp.chords.get(4).chord, "trailing F extracted");
        assertEquals(1, cp.chords.get(4).syllableIndex, "trailing F after syl 1");
        assertEquals("Dm7", cp.chords.get(5).chord, "Dm7 extracted");
        assertEquals(3, cp.chords.get(5).syllableIndex, "Dm7 anchored to '\\ncan' (syl 3)");

        // 4. Resolve chord ticks snapped to melody note onsets & round-trip into MIDI
        List<Long> noteTicks = new ArrayList<Long>();
        noteTicks.add(Long.valueOf(960L));   // amo
        noteTicks.add(Long.valueOf(1440L));  // re
        noteTicks.add(Long.valueOf(1920L));  // [Ritornello]
        noteTicks.add(Long.valueOf(2400L));  // can
        noteTicks.add(Long.valueOf(2880L));  // ta
        List<SyllableNoteEditorDialog.ChordAtTick> resolved =
                SyllableNoteEditorDialog.resolveImportedChordTicks(cp.chords, noteTicks, 480);
        assertEquals(6, resolved.size(), "6 resolved chords");
        assertEquals(0L, resolved.get(0).tick, "intro C at tick 0");
        assertEquals(480L, resolved.get(1).tick, "intro Am halfway to first note (480)");
        assertEquals(960L, resolved.get(2).tick, "NoChords at first note tick 960");
        assertEquals(1120L, resolved.get(3).tick, "mid-syllable G7 at 960 + 1/3 * 480 = 1120");
        assertEquals(1680L, resolved.get(4).tick, "trailing F halfway between 1440 and 1920 = 1680");
        assertEquals(2400L, resolved.get(5).tick, "Dm7 at note tick 2400");

        // End-to-end MIDI write with both lyrics and chords
        byte[] emptySmf = buildSmf(buildTrack(endOfTrack(0)));
        MidiEditorModel baseModel = MidiEditorModel.parse(emptySmf);
        baseModel.addNoteWithDuration(0, 960L, 0, 60, 100, 480L);
        baseModel.addNoteWithDuration(0, 1440L, 0, 62, 100, 480L);
        baseModel.addNoteWithDuration(0, 1920L, 0, 64, 100, 480L);
        baseModel.addNoteWithDuration(0, 2400L, 0, 65, 100, 480L);
        baseModel.addNoteWithDuration(0, 2880L, 0, 67, 100, 480L);
        byte[] smf = baseModel.toFileBytes();
        List<MidiFixer.SyllableSpec> specs = new ArrayList<MidiFixer.SyllableSpec>();
        for (int i = 0; i < cp.syllables.size(); i++) {
            specs.add(new MidiFixer.SyllableSpec(0, noteTicks.get(i).longValue(),
                    MidiFixer.META_LYRIC, MidiFixer.encodeEditedText(cp.syllables.get(i))));
        }
        byte[] withLyrics = MidiFixer.replaceSyllables(smf, Collections.<Long>emptySet(), 0, specs);
        byte[] withLyricsAndChords = SyllableNoteEditorDialog.applyImportedChordsToMidi(
                withLyrics, resolved, null, 0, true);
        MidiEditorModel parsedModel = MidiEditorModel.parse(withLyricsAndChords);
        List<MidiEditorModel.MidiEventItem> midiChords = parsedModel.getChordEvents();
        assertEquals(6, midiChords.size(), "all 6 imported chords stored in MIDI");
        assertEquals("C", MidiEditorModel.getChordText(midiChords.get(0)), "MIDI chord 0");
        assertEquals(0L, midiChords.get(0).tick, "MIDI chord 0 tick");
        assertEquals("NoChords", MidiEditorModel.getChordText(midiChords.get(2)), "MIDI chord 2");
        assertEquals(960L, midiChords.get(2).tick, "MIDI chord 2 tick");
        assertEquals("Dm7", MidiEditorModel.getChordText(midiChords.get(5)), "MIDI chord 5");
        assertEquals(2400L, midiChords.get(5).tick, "MIDI chord 5 tick");

        MidiFixer.PreviewData prev = MidiFixer.buildPreview(withLyricsAndChords, new MidiFixer.Options());
        String noChords = MidiFixer.renderPreviewEvents(prev.beforeEvents, false, false);
        String withChords = MidiFixer.renderPreviewEvents(prev.beforeEvents, false, true);
        assertTrue(noChords.contains("amore"), "lyrics present without chords");
        assertTrue(withChords.contains("Dm7"), "chords visible when showChords enabled");

        // 5. Regression tests for review findings
        // 5a. Monotonic chord order on am[G7]o[C]|[F]re
        SyllableNoteEditorDialog.ImportedLyricsAndChords orderTest =
                SyllableNoteEditorDialog.parseImportedLyricsAndChords("am[G7]o[C]|[F]re");
        assertEquals(3, orderTest.chords.size(), "3 chords on am[G7]o[C]|[F]re");
        List<SyllableNoteEditorDialog.ChordAtTick> orderTicks =
                SyllableNoteEditorDialog.resolveImportedChordTicks(
                        orderTest.chords, Arrays.asList(Long.valueOf(0L), Long.valueOf(480L)), 480);
        assertTrue(orderTicks.get(0).tick < orderTicks.get(1).tick, "G7 plays before C");
        assertTrue(orderTicks.get(1).tick < orderTicks.get(2).tick, "C plays before F");

        // 5b. Leading space preserved after carried chord (ciao[C]| mondo)
        SyllableNoteEditorDialog.ImportedLyricsAndChords spaceTest =
                SyllableNoteEditorDialog.parseImportedLyricsAndChords("ciao[C]| mondo");
        assertEquals(Arrays.asList("ciao", " mondo"), spaceTest.syllables,
                "carried chord does not drop leading space of next pipe syllable");

        // 5c. Export -> reimport preserves literal [C] inside pipe lyrics
        List<String> litBracket = Arrays.asList("Voce [C] ", "qui");
        String expBracket = SyllableNoteEditorDialog.formatLyricsForExport(litBracket, true);
        SyllableNoteEditorDialog.ImportedLyricsAndChords reBracket =
                SyllableNoteEditorDialog.parseImportedLyricsAndChords(expBracket);
        assertEquals(litBracket, reBracket.syllables, "literal [C] in pipe export survives reimport");
        assertEquals(0, reBracket.chords.size(), "escaped literal [C] is not parsed as chord");

        // 5d. Chord replacement with originalMidi does not delete newly imported META_TEXT lyric "B"
        byte[] origNoChords = buildSmf(buildTrack(endOfTrack(0)));
        List<MidiFixer.SyllableSpec> textSpecs = Arrays.asList(
                new MidiFixer.SyllableSpec(0, 480L, MidiFixer.META_TEXT, MidiFixer.encodeEditedText("B")));
        byte[] withTextB = MidiFixer.replaceSyllables(origNoChords, Collections.<Long>emptySet(), 0, textSpecs);
        byte[] withTextBAndChord = SyllableNoteEditorDialog.applyImportedChordsToMidi(
                withTextB,
                Arrays.asList(new SyllableNoteEditorDialog.ChordAtTick("Am", 960L)),
                null, 0, true, origNoChords);
        MidiFixer.PreviewData bPrev = MidiFixer.buildPreview(withTextBAndChord, new MidiFixer.Options());
        String bAll = MidiFixer.renderPreviewEvents(bPrev.beforeEvents, false, true);
        assertTrue(bAll.contains("B"), "newly imported META_TEXT lyric 'B' is preserved");
        assertTrue(bAll.contains("Am"), "imported chord 'Am' is added");

        passed++;
        System.out.println("PASS: testImportPipeSyllablesAndBracketChords");
    }

    private static void deleteTree(Path dir) {
        try {
            Files.walk(dir)
                    .sorted((a, b) -> b.compareTo(a))
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
        } catch (Exception ignored) {}
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + ": expected=<" + expected + "> actual=<" + actual + ">");
        }
    }
}
