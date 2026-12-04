package net.minecraftforge.fml.common;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Union of the Forge 1.13+ ({@code value}) and 1.8 - 1.12.2 ({@code modid}, ...) annotation. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Mod {
    String value() default "";
    String modid() default "";
    String name() default "";
    String version() default "";
    String acceptableRemoteVersions() default "";
    boolean clientSideOnly() default false;
}
