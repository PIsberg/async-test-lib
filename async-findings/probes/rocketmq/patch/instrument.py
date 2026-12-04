"""Adds prints to CompactionLog and changes nothing else: a file that is in the live list when a compaction
round overwrites it, but was neither compacted nor carried over, is reported as DROPPED.
Usage: python instrument.py <rocketmq checkout at rocketmq-all-5.5.1> <output directory>"""
import pathlib, sys

source = pathlib.Path(sys.argv[1]) / "store/src/main/java/org/apache/rocketmq/store/kv/CompactionLog.java"
text = source.read_text(encoding="utf-8")


def replace(old, new):
    global text
    assert text.count(old) == 1, old
    text = text.replace(old, new)


replace("            dest.getMappedFiles().clear();\n",
        "            for (MappedFile m : dest.getMappedFiles()) {\n"
        "                if (!mappedFileList.contains(m) && !src.getMappedFiles().contains(m)) {\n"
        "                    System.out.println(\"LOG DROPPED log file \" + m.getFileName());\n"
        "                }\n"
        "            }\n"
        "            dest.getMappedFiles().clear();\n")
replace("        currentMq.getMappedFiles().clear();\n",
        "        for (MappedFile m : currentMq.getMappedFiles()) {\n"
        "            if (!fileListToDelete.contains(m) && !compactMq.getMappedFiles().contains(m)) {\n"
        "                System.out.println(\"LOG DROPPED consume queue file \" + m.getFileName());\n"
        "            }\n"
        "        }\n"
        "        currentMq.getMappedFiles().clear();\n")
replace("            if (tpLog.isEmptyOrCurrentFileFull()) {\n",
        "            if (tpLog == current && queueOffset > 0 && tpLog.getLog().getMappedFiles().isEmpty()) {\n"
        "                System.out.println(\"LOG EMPTY \" + topic + \"/\" + queueId + \" a writer found the live compaction log empty at queue offset \" + queueOffset);\n"
        "            }\n"
        "            if (tpLog.isEmptyOrCurrentFileFull()) {\n")
replace("                    tpLog.roll();\n"
        "                } catch (IOException e) {\n"
        "                    log.error(\"create mapped file or consumerQueue exception: \", e);\n",
        "                    tpLog.roll();\n"
        "                    if (tpLog == current && queueOffset > 0 && tpLog.getLog().getLastMappedFile().getFileFromOffset() == 0) {\n"
        "                        System.out.println(\"LOG ZERO \" + topic + \"/\" + queueId + \" a writer started a new live file at offset 0 at queue offset \" + queueOffset);\n"
        "                    }\n"
        "                } catch (IOException e) {\n"
        "                    log.error(\"create mapped file or consumerQueue exception: \", e);\n")
replace("        mappedFileList.forEach(MappedFile::renameToDelete);\n",
        "        System.out.println(\"LOG ROUND \" + topic + \"/\" + queueId + \" in=\" + mappedFileList.stream().map(m -> m.getFile().getName().replaceFirst(\"^0+(?=.)\", \"\")).collect(Collectors.toList())\n"
        "            + \" out=\" + src.getMappedFiles().stream().map(m -> m.getFile().getName().replaceFirst(\"^0+(?=.)\", \"\")).collect(Collectors.toList())\n"
        "            + \" live=\" + dest.getMappedFiles().stream().map(m -> m.getFile().getName().replaceFirst(\"^0+(?=.)\", \"\")).collect(Collectors.toList())\n"
        "            + \" cq=\" + getCQ().getMappedFileQueue().getMappedFiles().stream().map(m -> m.getFile().getName().replaceFirst(\"^0+(?=.)\", \"\")).collect(Collectors.toList()));\n"
        "        mappedFileList.forEach(MappedFile::renameToDelete);\n")
# "widen" also sleeps 20 ms while the live file list is empty, so that the window is met in nearly every round
if len(sys.argv) > 3 and sys.argv[3] == "widen":
    replace("            dest.getMappedFiles().addAll(src.getMappedFiles());\n",
            "            try {\n"
            "                Thread.sleep(20);\n"
            "            } catch (InterruptedException e) {\n"
            "                Thread.currentThread().interrupt();\n"
            "            }\n"
            "            dest.getMappedFiles().addAll(src.getMappedFiles());\n")
out = pathlib.Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
(out / "CompactionLog.java").write_text(text, encoding="utf-8")
