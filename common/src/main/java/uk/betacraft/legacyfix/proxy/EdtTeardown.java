package uk.betacraft.legacyfix.proxy;

import java.awt.EventQueue;
import java.lang.reflect.Method;

/**
 * Runtime helper for EdtTeardownPatch.
 * <p>
 * The patched crash-panel method gets a prologue that calls
 * {@link #dispatchLater}: when the caller already runs on the EDT it
 * returns true and the original body executes inline; otherwise the same
 * call is re-queued on the EDT (reflection re-entry into the patched
 * method) and dispatchLater returns false, so the game thread returns
 * immediately without touching AWT.
 * <p>
 * This breaks the inf-20100629/0630 deadlock where the game thread runs
 * displayUnexpectedThrowable -> Container.removeAll -> peer dispose ->
 * Window.dispose -> EventQueue.invokeAndWait while holding the
 * AWTTreeLock, while the EDT blocks on that same lock.
 */
public final class EdtTeardown {
    private EdtTeardown() {
    }

    /**
     * @return true if the caller should run its body inline (already on EDT),
     *         false if the call was queued for the EDT and the caller must return.
     */
    public static boolean dispatchLater(final Object target, final String methodName, final String paramType, final Object arg) {
        if (EventQueue.isDispatchThread()) {
            return true;
        }

        final Method method = findMethod(target.getClass(), methodName, paramType);
        if (method == null) {
            // Cannot re-enter reliably; keep the old inline behaviour.
            return true;
        }

        Runnable body = new Runnable() {
            public void run() {
                try {
                    method.setAccessible(true);
                    method.invoke(target, arg);
                } catch (Throwable ignored) {
                }
            }
        };

        try {
            EventQueue.invokeLater(body);
        } catch (Throwable t) {
            // No EDT reachable (headless?): behave like the unpatched game.
            body.run();
        }

        return false;
    }

    private static Method findMethod(Class<?> cls, String name, String paramType) {
        Class<?> param = null;
        try {
            param = Class.forName(paramType, false, cls.getClassLoader());
        } catch (Throwable ignored) {
        }

        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            Method[] methods = c.getDeclaredMethods();
            for (Method m : methods) {
                if (!name.equals(m.getName()) || m.getParameterTypes().length != 1) {
                    continue;
                }
                if (param == null || m.getParameterTypes()[0].equals(param)) {
                    return m;
                }
            }
        }

        return null;
    }
}
