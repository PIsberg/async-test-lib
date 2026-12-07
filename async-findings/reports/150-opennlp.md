# Apache OpenNLP 3.0.0: DownloadUtil publishes a half-written model under its final name, so a concurrent or interrupted download poisons the cache; thread-safe ME classes clean (PDFBox 3.0.8 clean)

Build: `org.apache.opennlp:opennlp-tools` 3.0.0 (latest on Maven Central, lastUpdated 2026-11-17), models `opennlp-models-*` 1.3.0, `org.apache.pdfbox:pdfbox` 3.0.8 (latest, lastUpdated 2026-07-15), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/opennlp](../probes/opennlp). Agent: `includes=com.example;opennlp;org.apache.pdfbox;org.apache.fontbox`, alone and with `fields=true;collections=true`.

Picked for severity: 3.0.0 is the release that declares `SentenceDetectorME`, `TokenizerME`, `POSTaggerME`, `NameFinderME`, `LemmatizerME`, `ChunkerME`, `LanguageDetectorME` and the stemmers `@ThreadSafe` (new `OwnerOrPerThreadState` and `LastResultOwnerOrThreadLocal`), so a wrong result there would be a silent corruption in every shared pipeline. PDFBox was added because OpenNLP was clean on that part.

## Result

One defect, outside the `@ThreadSafe` classes. `DownloadUtil.downloadModel(URL, type)` (reached by `new SentenceDetectorME("en")`, `TokenizerME`, `POSTaggerME`, `LemmatizerME` and the `ThreadSafe*ME(String language)` constructors) does `if (!Files.exists(localFile)) { Files.copy(in, localFile, REPLACE_EXISTING); validateModel(...) }`. The file appears under its final name at the first byte and the checksum is verified only after the last one, so:

1. A second caller, thread or JVM that arrives while the first is downloading sees the file, finds no `.sha512` next to it, fetches the published checksum, hashes the half-written file and throws `IllegalStateException: SHA512 checksum validation failed`. A different interleaving gives `FileAlreadyExistsException`, because `Files.copy(..., REPLACE_EXISTING)` is a delete followed by an exclusive create.
2. A download that ends short (connection dropped, process killed) leaves the truncated file under the final name. Every later call in every later JVM takes the "already exists" branch, fails the same checksum, and keeps failing until someone deletes the file by hand from `~/.opennlp`.

The same class already writes the model index the right way (`createTempFile` in the target directory, then `ATOMIC_MOVE`), in `DownloadParser.storeLocalIndex`.

A local HTTP server stands in for dlcdn.apache.org (`OPENNLP_DOWNLOAD_BASE_URL`, a documented system property) and sends the 20,061 byte sentence model in 1 KB steps, 20 ms apart. Everything below ran against that server; the real host was never contacted.

| Probe | Setup | Unpatched | Patched copy of `DownloadUtil` |
|---|---|---|---|
| `DownloadRace concurrent` | 2 callers, second arrives 150 ms after the first | caller 1 fails the checksum, 4 of 4 runs | both ok, 1 of 1 |
| `DownloadRace truncated` | server cuts the first transfer at 6,144 bytes, then 3 retries against a healthy server | all 4 fail, 6,144 byte file stays on disk | first fails (temp file rejected), 3 of 3 retries ok, 20,061 byte file |
| `DownloadTest` (async-test-lib) | 2 workers x 12 rounds, one download folder per pair | 8 to 11 of 24 calls fail per run, in all three agent modes (checksum, or `FileAlreadyExistsException`) | not run under the harness |

The patch (probes/opennlp/patch, 15 changed lines): download into `Files.createTempFile` in the same folder, verify the temp file against the published checksum, `Files.move(..., ATOMIC_MOVE)` to the final name, then store the `.sha512`. The `.sha512` is written after the move, so a reader in that gap fetches the published checksum and verifies the complete file, which passes.

Severity: P3 level. A startup race when several threads or forked test JVMs first ask for a model by language, and a permanent failure after any interrupted first download. Verified on Windows only; the shared-file open of a growing file behaves the same way on Linux, but I did not run it there.

Clean areas (each also run with the agent off):

| Probe | Setup | Result |
|---|---|---|
| `Hammer` | 16 threads x 3,000 on one shared `SentenceDetectorME`, `TokenizerME`, `POSTaggerME`, `LemmatizerME`, `LanguageDetectorME`; spans, tags, lemmas, language and `probs()` compared with a single-thread reference | 48,000 of 48,000 equal |
| `Hammer -Dfresh=true` | 300 rounds on new instances (owner election and the single to multi mode switch race at start), 16 threads x 40 | 300 of 300 rounds equal |
| `HammerMore` | 16 threads x 30,000 on `CachingStemmer` (capacity 8, so evictions), `SharingStemmer`, `SnowballStemmer`; every 20th iteration `NameFinderME.find` with `clearAdaptiveData` and `probs()` on a tiny model trained in-process | 0 mismatches |
| `PdfHammer` | PDFBox: 16 threads x 150 load, `PDFTextStripper`, `PDFRenderer` of 6 PDFs using standard 14 fonts (FontMapper, font cache, CMap cache) | 0 mismatches |
| `PdfHammer -Dcold=true` | 8 fresh JVMs, 16 threads x 12 on the first use of FontMapper, results compared after the run | 0 mismatches |

Read, not run: `OwnerOrPerThreadState` and `LastResultOwnerOrThreadLocal` (owner CAS, `multiThreaded` flip under a lock, plain `ownerValue` read only by the owner) hold up on a reading of every interleaving of get, set and `clearForCurrentThread`. `NameFinderME` adaptive data is per thread, so on a pool the spans for a document depend on which documents that thread saw before unless the caller clears it; that is documented behaviour, not a defect. `DownloadUtil.availableModels` is a plain static written after a network read (unsafe publication in theory, not observed). `GISTrainer` (training only) turns an interrupt into `IllegalStateException` without restoring the flag.

## Upstream search

`gh search issues --repo apache/opennlp` for "DownloadUtil", "checksum download model", "partial download", "download truncated OR atomic OR corrupt model" and "DownloadUtil concurrent": nothing about this. Related but different: #1394 (closed, index read over the network even when the model is cached; its fix added the atomic index copy) and #1506 (closed, `AbstractClassPathModelFinder.findModels` not thread-safe). The Apache JIRA was not searched. Not filed upstream.

## async-test-lib

`DownloadTest`, `NlpTest` (8 workers x 200 rounds on shared sentence detector, tokenizer, POS tagger), `PdfTest` (8 x 60), all with `detectAll = true`.

| Test | Agent | Result | Test time | Reported |
|---|---|---|---|---|
| `DownloadTest` | off | 14 ok, 10 failed | 5.3 s | `SystemPropertyMutationDetector` on `OPENNLP_DOWNLOAD_HOME` (my test sets it per pair; not the defect) |
| `DownloadTest` | default | 13 ok, 11 failed | 3.8 s | same property finding |
| `DownloadTest` | `fields=true;collections=true` | 16 ok, 8 failed | 3.8 s | same, plus `SharedCollectionDetector` PROMPT on a `HashMap` read by 2 threads |
| `NlpTest` | off | 1,600 of 1,600 right | 3.8 s | nothing |
| `NlpTest` | default | 1,600 of 1,600 | 7.4 s | `AtomicityValidator` PROMPT: `LastResultOwnerOrThreadLocal.set` "written by 8 threads with no lock" |
| `NlpTest` | `fields=true;collections=true` | 1,600 of 1,600 | 33.7 s | nothing |
| `PdfTest` | off | 480 of 480 | 5.0 s | nothing |
| `PdfTest` | default | 480 of 480 | 5.5 s | `AtomicityValidator` PROMPT on 8 fields of per-document objects (`COSBase.key`, `PDFontDescriptor.ascent`, `PDFStreamEngine.textMatrix`, ...) |
| `PdfTest` | `fields=true;collections=true` | 480 of 480 | 3.4 s | nothing |

The library did not detect the download defect in any configuration. A file check-then-act (`Files.exists` then an in-place write of the same path from two threads) has no detector; enhancement drafted. The two `AtomicityValidator` prompts are the #1871 shape (per-thread or per-call state written by every thread); `OwnerLocalTest` isolates the OpenNLP one: `LastResultOwnerOrThreadLocal.set` from 8 workers is reported by the default agent, a plain `ThreadLocal.set` control is not, `fields=true` reports neither. Comment drafted on #1871, no new issue.

## Running it

```bash
cd async-findings/probes/opennlp
export JAVA_HOME="C:/Program Files/Java/jdk-21.0.13.1"
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"       # use : instead of ; outside Windows
java -cp "$CP" com.example.DownloadRace concurrent    # caller 1 fails the checksum
java -cp "$CP" com.example.DownloadRace truncated     # every retry fails
# patched control: compile patch/opennlp/tools/util/DownloadUtil.java into target/patched and put it first
mkdir -p target/patched && javac -d target/patched -cp "$(cat target/cp.txt)" patch/opennlp/tools/util/DownloadUtil.java
java -cp "target/patched;$CP" com.example.DownloadRace concurrent
java -Dthreads=16 -Diters=3000 -cp "$CP" com.example.Hammer
java -Dthreads=16 -Diters=40 -Drounds=300 -Dfresh=true -cp "$CP" com.example.Hammer
java -cp "$CP" com.example.HammerMore
java -Dcold=true -cp "$CP" com.example.PdfHammer
mvn -B test -Dtest=DownloadTest          # add -Dprobe.agent= to run without the agent
```

## Not verified

- Linux and macOS, a real network (the real dlcdn.apache.org was not contacted), two JVMs racing on one folder (two threads in one JVM were used), the patch under `DownloadTest`.
- NER with a published model (none on Central; a tiny in-process model was used), `ChunkerME`, `DependencyParserME`, `HunspellStemmer`, `TermVector`, the `ThreadSafe*ME` deprecated wrappers, ONNX modules, UIMA.
- PDFBox: embedded and non-embedded TrueType, CJK CMaps, concurrent writes to one `PDDocument` (documented not thread-safe), `PDFMergerUtility`.

## Upstream

Reported upstream on 2026-12-07 as [apache/opennlp#1735](https://github.com/apache/opennlp/issues/1735) with an asserting `DownloadTest`; the candidate no longer uses `ATOMIC_MOVE` over an existing file (Windows `AccessDeniedException`). See [the upstream reports list](../upstream-reports.md).
