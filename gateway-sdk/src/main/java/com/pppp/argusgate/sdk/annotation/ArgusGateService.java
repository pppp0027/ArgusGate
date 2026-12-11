package com.pppp.argusgate.sdk.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Repeatable(ArgusGateServices.class)
public @interface ArgusGateService {
    String service();
    ArgusGateProtocol protocol() default ArgusGateProtocol.HTTP;
    String group() default "";
    String port() default "";
    String weight() default "";
    String version() default "";
    String[] metadata() default {};
}
