"""Candidate fix: replaceFiles empties the live file lists and fills them again while holding only the read
lock, so a writer can find the compaction log empty and start a new file at offset 0, over the compacted
head. Hold the put lock across the swap. The instrumentation of instrument.py is applied on top.
Usage: python swap-under-put-lock.py <rocketmq checkout at rocketmq-all-5.5.1> <output directory>"""
import pathlib, subprocess, sys

here = pathlib.Path(__file__).parent
subprocess.run([sys.executable, str(here / "instrument.py"), *sys.argv[1:]], check=True)
source = pathlib.Path(sys.argv[2]) / "CompactionLog.java"
text = source.read_text(encoding="utf-8")


def replace(old, new):
    global text
    assert text.count(old) == 1, old
    text = text.replace(old, new)


replace("        dest.getMappedFiles().stream()\n"
        "            .filter(m -> !mappedFileList.contains(m))\n",
        "        putMessageLock.lock();\n"
        "        try {\n"
        "        dest.getMappedFiles().stream()\n"
        "            .filter(m -> !mappedFileList.contains(m))\n")
replace("        } finally {\n"
        "            readMessageLock.unlock();\n"
        "        }\n"
        "    }\n"
        "\n"
        "    protected void replaceCqFiles(",
        "        } finally {\n"
        "            readMessageLock.unlock();\n"
        "        }\n"
        "        } finally {\n"
        "            putMessageLock.unlock();\n"
        "        }\n"
        "    }\n"
        "\n"
        "    protected void replaceCqFiles(")
source.write_text(text, encoding="utf-8")
