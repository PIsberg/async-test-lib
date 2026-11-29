package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.lucene.analysis.core.WhitespaceAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class LuceneConcurrentAddProbeTest {
    private ByteBuffersDirectory dir;
    private IndexWriter writer;
    private final AtomicInteger added = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        dir = new ByteBuffersDirectory();
        writer = new IndexWriter(dir, new IndexWriterConfig(new WhitespaceAnalyzer()));
    }

    @AfterEach
    void tearDown() throws IOException {
        writer.commit();
        try (DirectoryReader reader = DirectoryReader.open(dir)) {
            assertEquals(added.get(), reader.numDocs(), "a document added by a thread was lost");
        } finally {
            writer.close();
            dir.close();
        }
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true)
    void addDocumentIsNeverLost() throws IOException {
        Document doc = new Document();
        doc.add(new StringField("id", UUID.randomUUID().toString(), Field.Store.NO));
        writer.addDocument(doc);
        added.incrementAndGet();
    }
}
