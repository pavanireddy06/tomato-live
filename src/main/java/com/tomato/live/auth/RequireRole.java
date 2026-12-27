package com.tomato.live.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Endpoint needs a JWT with one of these roles (admin is always allowed). No annotation = public. */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RequireRole {
    String[] value();

    /** Allow ?token=... because browser EventSource cannot set an Authorization header. */
    boolean queryToken() default false;
}
