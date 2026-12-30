package se.deversity.asynctest.agent;

import net.bytebuddy.agent.builder.ResettableClassFileTransformer;
import org.jspecify.annotations.Nullable;

import java.lang.instrument.IllegalClassFormatException;
import java.security.ProtectionDomain;

/**
 * Weaves a loaded class from the bytes the JVM hands over, the way one that is only loading is woven.
 *
 * <p>Given the loaded class, Byte Buddy describes it by reflection, and that loads every class its method and field
 * signatures name. They load on the weaving thread, on which Byte Buddy passes every class over that turns up
 * meanwhile, so each of them stayed unwoven and no line said so. A second weaving (#715) lost the corpus its finding in
 * Eclipse Collections' {@code ResizeContainer} that way. Without the class, Byte Buddy reads the bytes, which loads
 * nothing; it does the same itself where reflection fails.
 */
final class WovenFromBytes extends ResettableClassFileTransformer.WithDelegation {

    WovenFromBytes(ResettableClassFileTransformer weaving) {
        super(weaving);
    }

    @Override
    public byte @Nullable [] transform(@Nullable Module module, @Nullable ClassLoader loader, @Nullable String name,
                                       @Nullable Class<?> loaded, @Nullable ProtectionDomain domain, byte[] original)
            throws IllegalClassFormatException {
        return classFileTransformer.transform(module, loader, name, null, domain, original);
    }
}
