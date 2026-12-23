package uk.betacraft.legacyfix.patch.impl.misc;

import javassist.CtClass;
import javassist.CtMethod;
import javassist.bytecode.BadBytecode;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ConstPool;
import javassist.bytecode.Opcode;
import uk.betacraft.legacyfix.Logger;
import uk.betacraft.legacyfix.patch.GameClasses;
import uk.betacraft.legacyfix.patch.api.Patch;
import uk.betacraft.legacyfix.patch.api.PatchPool;
import uk.betacraft.legacyfix.patch.api.PatchUnapplicableException;
import uk.betacraft.legacyfix.patch.api.Transformer;

/**
 * Runs the applet-era crash panel (MinecraftAppletImpl.displayUnexpectedThrowable)
 * on the EDT instead of the game thread.
 * <p>
 * Bug6 forensics reclassified the inf-20100629/0630 freeze: the second game
 * thread came from AppletLauncher double-launching the explicit applet class
 * (fixed in AppletLauncher.launch itself). The teardown analysis still holds
 * as a downstream hazard: on a real crash the panel runs
 * {@code applet.removeAll()} on the game thread, and under Cacio peer
 * cascading that is removeAll -> peer dispose -> Window.dispose ->
 * EventQueue.invokeAndWait while holding the AWTTreeLock - a deterministic
 * deadlock that freezes the whole UI instead of showing the crash report.
 * <p>
 * The patch injects a prologue that re-queues the whole method on the EDT via
 * {@code uk.betacraft.legacyfix.proxy.EdtTeardown} (see that class for the
 * contract), so a genuine crash degrades to an async panel instead of a
 * UI-wide deadlock. Desktop JDK behavior is equivalent (panel appears a
 * moment later); on the EDT the body still runs inline.
 * <p>
 * Shape-gated (no obfuscated names hardcoded): matches a method on a direct
 * subclass of the Minecraft class taking one reference parameter whose body
 * calls removeAll()V + validate()V. Classic/indev keep their panel on the
 * applet class itself, so this is a no-op there; it hits the infdev
 * impl classes (0630 r / 0629 p) and the beta-era MinecraftAppletImpl.
 */
public class EdtTeardownPatch extends Patch {
    private static final String HELPER_CLASS = "uk.betacraft.legacyfix.proxy.EdtTeardown";
    private static final String DISPATCH_DESC =
        "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)Z";

    public EdtTeardownPatch() {
        super("edtTeardown", "Runs the applet crash panel on the EDT", true);
    }

    @Override
    public boolean shouldApply(PatchPool patchPool) {
        // Applet-era games only (Classic..Beta): the crash panel lives in the
        // MinecraftApplet/MinecraftAppletImpl chain. 1.0+ has no such panel.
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
    }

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
}
