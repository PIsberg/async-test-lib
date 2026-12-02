package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.generic.GenericDatumWriter;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.io.BinaryDecoder;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One shared Schema and one shared datum writer/reader pair: binary round trips from 6 threads must be exact. */
class AvroSharedSchemaProbeTest {
    Schema schema;
    GenericDatumWriter<GenericRecord> writer;
    GenericDatumReader<GenericRecord> reader;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        schema = SchemaBuilder.record("Rec").fields()
                .requiredLong("id").requiredString("name")
                .name("tags").type().array().items().stringType().noDefault()
                .name("m").type().map().values().intType().noDefault().endRecord();
        writer = new GenericDatumWriter<>(schema);
        reader = new GenericDatumReader<>(schema);
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors + " schemaStr=" + schema.toString().length());
        assertEquals(0, errors.get(), "encode or decode threw");
        assertEquals(0, wrong.get(), "round trip changed a record, or the schema's own text/hash changed");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            GenericRecord r = new GenericData.Record(schema);
            r.put("id", (long) n);
            r.put("name", "n" + n);
            r.put("tags", java.util.List.of("a" + n, "b"));
            r.put("m", java.util.Map.of("k" + n, n));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            BinaryEncoder enc = EncoderFactory.get().binaryEncoder(out, null);
            writer.write(r, enc);
            enc.flush();
            BinaryDecoder dec = DecoderFactory.get().binaryDecoder(out.toByteArray(), null);
            GenericRecord back = reader.read(null, dec);
            if (!back.get("id").equals((long) n) || !back.get("name").toString().equals("n" + n)
                    || back.get("tags").toString().equals("[a" + n + ", b]") == false
                    || !back.get("m").toString().equals("{k" + n + "=" + n + "}")) wrong.incrementAndGet();
            if (schema.toString().length() != schema.toString().length() || schema.hashCode() != schema.hashCode()) wrong.incrementAndGet();
            if (!Schema.parse(schema.toString()).equals(schema)) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
