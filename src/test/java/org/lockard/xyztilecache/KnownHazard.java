package org.lockard.xyztilecache;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;

/**
 * A test of behaviour the application does not have yet: it states what should happen, and today
 * its assertions fail. While annotated, the test passes when an assertion fails (the hazard is
 * reproduced) and fails when all of them hold, so the fix has to remove the annotation. Errors that
 * are not assertions (a broken set-up) fail the test either way.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(KnownHazard.Expectation.class)
public @interface KnownHazard {

  /** The hazard's number in the review and the plan step that fixes it, e.g. "H1, fixed in 1.2". */
  String value();

  class Expectation implements InvocationInterceptor {
    @Override
    public void interceptTestMethod(
        Invocation<Void> invocation,
        ReflectiveInvocationContext<Method> invocationContext,
        ExtensionContext extensionContext)
        throws Throwable {
      Method test = invocationContext.getExecutable();
      String hazard = test.getAnnotation(KnownHazard.class).value();
      try {
        invocation.proceed();
      } catch (AssertionError | ConditionTimeoutException e) {
        // The line says which assertion failed: it must be the hazard's, not one of the set-up.
        int line =
            Arrays.stream(e.getStackTrace())
                .filter(f -> f.getClassName().equals(test.getDeclaringClass().getName()))
                .mapToInt(StackTraceElement::getLineNumber)
                .findFirst()
                .orElse(-1);
        System.out.printf(
            "Known hazard %s reproduced by %s (line %d): %s%n",
            hazard,
            test.getName(),
            line,
            String.valueOf(e.getMessage()).strip().replace('\n', ' '));
        return;
      }
      throw new AssertionError(
          "Hazard "
              + hazard
              + " no longer reproduces: remove @KnownHazard from "
              + test.getName()
              + ".");
    }
  }
}
