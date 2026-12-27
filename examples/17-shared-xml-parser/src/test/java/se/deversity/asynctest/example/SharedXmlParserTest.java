package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import java.io.StringReader;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates the SharedXmlParserDetector (Phase 12).
 *
 * THE BUG: An XML service holds a single shared DocumentBuilder.
 * DocumentBuilder is stateful and NOT thread-safe: concurrent parse()
 * calls share internal SAX parser state (entity resolver, error handler,
 * locator) and produce corrupted Documents or throw unexpected exceptions.
 *
 * WHY @Test PASSES: Sequential parsing means only one thread uses the
 * DocumentBuilder at a time — no concurrent state corruption.
 *
 * WHY @AsyncTest DETECTS THE BUG: The detector tracks which
 * threads access each parser instance and reports when multiple threads
 * share one instance.
 */
class SharedXmlParserTest {

    private static final String XML_TEMPLATE = "<item><id>%d</id><value>%s</value></item>";

    private DocumentBuilder sharedBuilder;

    @BeforeEach
    void setUp() throws Exception {
        sharedBuilder = DocumentBuilderFactory.newInstance().newDocumentBuilder();
    }

    static class XmlProcessor {
        private final DocumentBuilder builder;

        XmlProcessor(DocumentBuilder builder) { this.builder = builder; }

        Document parse(String xml) throws Exception {
            return builder.parse(new InputSource(new StringReader(xml)));
        }
    }

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    @Test
    void part1_parseXml_singleThread() throws Exception {
        XmlProcessor proc = new XmlProcessor(sharedBuilder);
        String xml = String.format(XML_TEMPLATE, 1, "hello");
        Document doc = proc.parse(xml);
        assertNotNull(doc.getElementsByTagName("id").item(0));
    }

    // =========================================================================
    // Part 2: @AsyncTest, where the detector reports the bug
    // =========================================================================

    /**
     * Four workers parse with the one DocumentBuilder in the same round.
     */
    @Disabled("Remove @Disabled to see the bug reported by SharedXmlParserDetector")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.SHARED_XML_PARSER)
    void part2_detectsSharedParser() {
        AsyncTestContext.sharedXmlParserDetector()
                .recordAccess(sharedBuilder, "DocumentBuilder", Thread.currentThread());
        try {
            new XmlProcessor(sharedBuilder).parse(String.format(XML_TEMPLATE, 1, "hello"));
        } catch (Exception corrupted) {
            // The shared parser may tear its own state and throw. That is the bug, but an exception that
            // left the body would fail the run before the detector's report.
        }
    }

    // =========================================================================
    // Part 3: Fixed — new DocumentBuilder per thread via ThreadLocal
    // =========================================================================

    private static final ThreadLocal<DocumentBuilder> THREAD_LOCAL_BUILDER =
            ThreadLocal.withInitial(() -> {
                try { return DocumentBuilderFactory.newInstance().newDocumentBuilder(); }
                catch (Exception e) { throw new RuntimeException(e); }
            });

    @Test
    void part3_fixed_threadLocalBuilder() throws Exception {
        DocumentBuilder localBuilder = THREAD_LOCAL_BUILDER.get();
        String xml = String.format(XML_TEMPLATE, 1, "hello");
        Document doc = localBuilder.parse(new InputSource(new StringReader(xml)));
        assertNotNull(doc.getElementsByTagName("id").item(0));
    }

    /** The same run on the fixed code, with the same detector listening: no finding. */
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.SHARED_XML_PARSER)
    void part3_fixed_threadLocalBuilder_concurrent() throws Exception {
        DocumentBuilder localBuilder = THREAD_LOCAL_BUILDER.get();
        AsyncTestContext.sharedXmlParserDetector()
                .recordAccess(localBuilder, "DocumentBuilder", Thread.currentThread());
        Document doc = new XmlProcessor(localBuilder).parse(String.format(XML_TEMPLATE, 1, "hello"));
        assertEquals("hello", doc.getElementsByTagName("value").item(0).getTextContent());
    }
}
