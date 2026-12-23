package se.deversity.asynctest.example;

/** The one codec this example registers, in {@code META-INF/services}. */
public final class Base64Codec implements Codecs.Codec {

    @Override
    public String name() {
        return "base64";
    }
}
