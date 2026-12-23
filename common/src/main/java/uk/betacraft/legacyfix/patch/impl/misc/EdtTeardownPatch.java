package uk.betacraft.legacyfix.patch.impl.misc;

import javassist.CtClass;
import javassist.CtMethod;
import javassist.bytecode.BadBytecode;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ConstPool;
import javassist.bytecode.MethodInfo;
import javassist.bytecode.Opcode;
import uk.betacraft.legacyfix.Logger;
import uk.betacraft.legacyfix.patch.GameClasses;
import uk.betacraft.legacyfix.patch.api.CtTransformer;
import uk.betacraft.legacyfix.patch.api.Patch;
import uk.betacraft.legacyfix.patch.api.PatchPool;
import uk.betacraft.legacyfix.patch.api.PatchUnapplicableException;
import uk.betacraft.legacyfix.patch.api.Transformer;

/**
 * Fixes the inf-20100629/0630 Android freeze (double "Minecraft main thread"
 * racing on the AWTTreeLock).
 * <p>
 * Part A: the applet-implementation crash panel
 * (MinecraftAppletImpl.displayUnexpectedThrowable) runs
 * {@code applet.removeAll()} on the game thread. On Cacio, peer dispose
 * cascades into Window.dispose -> EventQueue.invokeAndWait while the game
 * thread holds the AWTTreeLock, while the EDT blocks on that same lock -
 * a deterministic deadlock. The patch injects a prologue that re-queues the
 * whole method on the EDT via {@code uk.betacraft.legacyfix.proxy.EdtTeardown}
 * (see that class for the contract), so the game thread never holds AWT
 * state across invokeAndWait. Desktop JDK teardown becomes async but equivalent.
 * <p>
 * Part B: MinecraftApplet.shutdown() nulls its game-thread field
 * unconditionally after {@code join(10000)}, even when the thread is still
 * alive and stuck on AWT. The next addNotify then passes the
 * "mcThread == null" guard and starts a second game thread. The patch inserts
 * an {@code isAlive()} check before the field nulling: a still-running thread
 * keeps the reference, blocking the double start.
 * <p>
 * Shape-gated (no obfuscated names hardcoded):
 * A matches a method on a direct subclass of the Minecraft class taking one
 * reference parameter whose body calls removeAll()V + validate()V;
 * B matches a method of the applet class that calls Thread.join(J)V and then
 * stores null into a java.lang.Thread field of the same class.
 * Classic/indev/beta applets have no crash-panel method on the impl subclass,
 * so A is a no-op there; B applies wherever the shutdown shape exists.
 */
public class EdtTeardownPatch extends Patch {
    private static final String HELPER_CLASS = "uk.betacraft.legacyfix.proxy.EdtTeardown";
    private static final String DISPATCH_DESC =
        "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)Z";

    public EdtTeardownPatch() {
        super("edtTeardown", "Runs the applet crash panel on the EDT and blocks double game-thread start after a stuck shutdown", true);
    }

    @Override
    public boolean shouldApply(PatchPool patchPool) {
        // Applet-era games only (Classic..Infdev): the crash panel and the
        // mcThread join/null shutdown shape live in the MinecraftApplet chain.
        return super.shouldApply(patchPool) &&
            (
                patchPool.getRawClass("com.mojang.minecraft.MinecraftApplet") != null ||
                patchPool.getRawClass("net.minecraft.client.MinecraftApplet") != null
            );
    }

    @Override
    public void apply(final PatchPool patchPool) throws Exception {
        final String appletClassName = GameClasses.findMinecraftAppletClass(patchPool);
        if (appletClassName == null) {
            throw new PatchUnapplicableException("No applet class found");
        }

        final String minecraftClassName = GameClasses.findMinecraftClass(patchPool);
        if (minecraftClassName == null) {
            throw new PatchUnapplicableException("No Minecraft class found");
        }

        patchCrashPanel(patchPool, minecraftClassName);
        patchShutdownGuard(patchPool, appletClassName);
    }

    // --- Part A: crash panel teardown -> EDT ---

    private void patchCrashPanel(final PatchPool patchPool, final String minecraftClassName) {
        patchPool.addTransformer(new Transformer() {
            private boolean applied = false;

            public byte[] transform(String name, byte[] bytecode) throws Exception {
                if (this.applied || name == null || !mentions(bytecode, "removeAll")) {
                    return null;
                }

                CtClass ctClass = ctFromBytes(name, bytecode);
                try {
                    String superclass = ctClass.getClassFile().getSuperclass();
                    if (superclass == null || !minecraftClassName.equals(superclass.replace('/', '.'))) {
                        return null;
                    }

                    for (CtMethod method : ctClass.getDeclaredMethods()) {
                        String descriptor = method.getMethodInfo().getDescriptor();
                        if (!isSingleReferenceVoid(descriptor)) {
                            continue;
                        }

                        CodeAttribute ca = method.getMethodInfo().getCodeAttribute();
                        if (ca == null || !callsTeardownPair(ca)) {
                            continue;
                        }

                        injectEdtPrologue(method, ca, descriptor);
                        this.applied = true;
                        Logger.debug("edtTeardown", "Crash panel teardown re-queued on EDT in " + name + "." + method.getName());
                        return ctClass.toBytecode();
                    }

                    return null;
                } finally {
                    ctClass.detach();
                }
            }
        });
    }

    private static boolean isSingleReferenceVoid(String descriptor) {
        // "(Lxxx;)V" with exactly one parameter
        return descriptor.startsWith("(L")
            && descriptor.endsWith(")V")
            && descriptor.indexOf(';') == descriptor.length() - 3;
    }

    private boolean callsTeardownPair(CodeAttribute ca) {
        ConstPool cp = ca.getConstPool();
        CodeIterator it = ca.iterator();
        boolean removeAll = false;
        boolean validate = false;

        try {
            while (it.hasNext()) {
                int pos = it.next();
                if (it.byteAt(pos) != Opcode.INVOKEVIRTUAL) {
                    continue;
                }

                int index = it.u16bitAt(pos + 1);
                if (!"()V".equals(cp.getMethodrefType(index))) {
                    continue;
                }

                String refName = cp.getMethodrefName(index);
                if ("removeAll".equals(refName)) {
                    removeAll = true;
                } else if ("validate".equals(refName)) {
                    validate = true;
                }
            }
        } catch (BadBytecode ignored) {
            return false;
        }

        return removeAll && validate;
    }

    private void injectEdtPrologue(CtMethod method, CodeAttribute ca, String descriptor) throws Exception {
        ConstPool cp = method.getMethodInfo().getConstPool();
        CodeIterator it = ca.iterator();

        String paramType = descriptor.substring(2, descriptor.indexOf(';')).replace('/', '.');

        int helperClass = cp.addClassInfo(HELPER_CLASS);
        int dispatchRef = cp.addMethodrefInfo(helperClass,
            cp.addNameAndTypeInfo("dispatchLater", DISPATCH_DESC));
        int nameConst = cp.addStringInfo(method.getName());
        int paramConst = cp.addStringInfo(paramType);

        // ALOAD_0; LDC_W name; LDC_W paramType; ALOAD_1;
        // INVOKESTATIC dispatchLater(...)Z; IFNE +4; RETURN; <original body>
        it.insertGap(0, 15);
        it.writeByte(Opcode.ALOAD_0, 0);
        it.writeByte(Opcode.LDC_W, 1);
        it.write16bit(nameConst, 2);
        it.writeByte(Opcode.LDC_W, 4);
        it.write16bit(paramConst, 5);
        it.writeByte(Opcode.ALOAD_1, 7);
        it.writeByte(Opcode.INVOKESTATIC, 8);
        it.write16bit(dispatchRef, 9);
        it.writeByte(Opcode.IFNE, 11);
        it.write16bit(4, 12);
        it.writeByte(Opcode.RETURN, 14);
        ca.computeMaxStack();
    }

    // --- Part B: shutdown() must not discard a still-alive game thread ---

    private void patchShutdownGuard(final PatchPool patchPool, final String appletClassName) {
        patchPool.addCtTransformer(appletClassName, new CtTransformer() {
            public void transform(CtClass ctClass) throws Exception {
                for (CtMethod method : ctClass.getDeclaredMethods()) {
                    MethodInfo mi = method.getMethodInfo();
                    CodeAttribute ca = mi.getCodeAttribute();
                    if (ca == null || !joinsThread(mi)) {
                        continue;
                    }

                    if (insertAliveGuard(mi, ca, ctClass.getName())) {
                        Logger.debug("edtTeardown", "isAlive() guard added before mcThread nulling in "
                            + ctClass.getName() + "." + method.getName());
                        return;
                    }
                }
            }
        });
    }

    private boolean joinsThread(MethodInfo mi) {
        ConstPool cp = mi.getConstPool();
        CodeIterator it = mi.getCodeAttribute().iterator();

        try {
            while (it.hasNext()) {
                int pos = it.next();
                if (it.byteAt(pos) != Opcode.INVOKEVIRTUAL) {
                    continue;
                }

                int index = it.u16bitAt(pos + 1);
                if ("java.lang.Thread".equals(cp.getMethodrefClassName(index))
                    && "join".equals(cp.getMethodrefName(index))
                    && "(J)V".equals(cp.getMethodrefType(index))
                ) {
                    return true;
                }
            }
        } catch (BadBytecode ignored) {
        }

        return false;
    }

    private boolean insertAliveGuard(MethodInfo mi, CodeAttribute ca, String className) {
        ConstPool cp = mi.getConstPool();
        CodeIterator it = ca.iterator();

        try {
            while (it.hasNext()) {
                int pos = it.next();
                if (it.byteAt(pos) != Opcode.ACONST_NULL) {
                    continue;
                }

                int put = it.next();
                if (it.byteAt(put) != Opcode.PUTFIELD) {
                    continue;
                }

                int fieldIndex = it.u16bitAt(put + 1);
                if (!"Ljava/lang/Thread;".equals(cp.getFieldrefType(fieldIndex))
                    || !className.equals(cp.getFieldrefClassName(fieldIndex))
                ) {
                    continue;
                }

                int threadClass = cp.addClassInfo("java.lang.Thread");
                int isAliveRef = cp.addMethodrefInfo(threadClass,
                    cp.addNameAndTypeInfo("isAlive", "()Z"));

                // Stack on entry: [objectref] (pushed by the original code before ACONST_NULL).
                // DUP; GETFIELD mcThread; INVOKEVIRTUAL isAlive()Z;
                // IFEQ +5 -> dead-thread path; POP; RETURN -> alive-thread path;
                // ACONST_NULL; PUTFIELD mcThread; <rest> (original tail, untouched).
                // The POP on the alive path drops the objectref so RETURN sees an empty stack.
                it.insertGap(pos, 12);
                it.writeByte(Opcode.DUP, pos);
                it.writeByte(Opcode.GETFIELD, pos + 1);
                it.write16bit(fieldIndex, pos + 2);
                it.writeByte(Opcode.INVOKEVIRTUAL, pos + 4);
                it.write16bit(isAliveRef, pos + 5);
                it.writeByte(Opcode.IFEQ, pos + 7);
                it.write16bit(5, pos + 8);
                it.writeByte(Opcode.POP, pos + 10);
                it.writeByte(Opcode.RETURN, pos + 11);
                ca.computeMaxStack();
                return true;
            }
        } catch (BadBytecode ignored) {
        }

        return false;
    }
}
