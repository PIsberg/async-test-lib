"""Candidate fix that shows the cause: two writers finish a commit, both find the same REQUESTED clean, and both try
to move it to INFLIGHT. The one that loses gets "Failed to create immutable file ... .clean.inflight";
checkIfOtherWriterCommitted forgives that only if the winner has already COMPLETED the clean, so commit() throws.
With this patch the loser leaves the clean to the winner.
Usage: python leave-clean-to-other-writer.py <hudi checkout at release-1.2.1> <output directory>"""
import pathlib, sys

source = pathlib.Path(sys.argv[1]) / "hudi-client/hudi-client-common/src/main/java/org/apache/hudi/table/action/clean/CleanActionExecutor.java"
text = source.read_text(encoding="utf-8")
head = "  private void checkIfOtherWriterCommitted(HoodieInstant hoodieInstant, HoodieIOException e) {\n"
assert text.count(head) == 1
text = text.replace(head, head
        + "    if (String.valueOf(e.getMessage()).contains(\"Failed to create immutable file\")\n"
        + "        && String.valueOf(e.getMessage()).endsWith(\".clean.inflight\")) {\n"
        + "      System.out.println(\"PATCH left to the other writer: \" + hoodieInstant.requestedTime());\n"
        + "      return;\n"
        + "    }\n")
out = pathlib.Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
(out / "CleanActionExecutor.java").write_text(text, encoding="utf-8")
