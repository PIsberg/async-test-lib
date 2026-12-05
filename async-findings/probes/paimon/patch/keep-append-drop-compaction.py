"""Candidate fix that shows the cause: one commit() publishes the new files as an APPEND snapshot and the
writer's compaction as a second, COMPACT, snapshot. When the second one conflicts after the first is already
published, drop the compaction and return, instead of throwing as if nothing had been committed.
Usage: python keep-append-drop-compaction.py <paimon checkout at release-2.1.1> <output directory>"""
import pathlib, sys

source = pathlib.Path(sys.argv[1]) / "paimon-core/src/main/java/org/apache/paimon/operation/FileStoreCommitImpl.java"
text = source.read_text(encoding="utf-8")
start = text.index("    public int commit(ManifestCommittable committable, boolean checkAppendFiles) {")
end = text.index("    private void reportCommit(", start)
body = text[start:end]
head = ("            if (!changes.compactTableFiles.isEmpty()\n"
        "                    || !changes.compactChangelog.isEmpty()\n"
        "                    || !changes.compactIndexFiles.isEmpty()) {\n"
        "                attempts +=\n")
tail = ("                                null);\n"
        "                generatedSnapshot += 1;\n"
        "            }\n"
        "        } finally {\n")
assert body.count(head) == 1 and body.count(tail) == 1
body = body.replace(head, head.replace("                attempts +=\n", "                try {\n                attempts +=\n"))
body = body.replace(tail,
        "                                null);\n"
        "                generatedSnapshot += 1;\n"
        "                } catch (RuntimeException e) {\n"
        "                    if (generatedSnapshot == 0) {\n"
        "                        throw e;\n"
        "                    }\n"
        "                    System.out.println(\"PATCH the new files are committed, compaction dropped: \" + e.getMessage().split(\"\\n\")[0]);\n"
        "                }\n"
        "            }\n"
        "        } finally {\n")
out = pathlib.Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
(out / "FileStoreCommitImpl.java").write_text(text[:start] + body + text[end:], encoding="utf-8")
