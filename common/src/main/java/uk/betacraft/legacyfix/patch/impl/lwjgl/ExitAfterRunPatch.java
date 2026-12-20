package uk.betacraft.legacyfix.patch.impl.lwjgl;

import javassist.CtClass;
import javassist.CtMethod;
import javassist.bytecode.BadBytecode;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ExceptionTable;
import javassist.bytecode.MethodInfo;
import javassist.bytecode.Opcode;
import uk.betacraft.legacyfix.Logger;
import uk.betacraft.legacyfix.patch.GameClasses;
import uk.betacraft.legacyfix.patch.api.CtTransformer;
import uk.betacraft.legacyfix.patch.api.Patch;
import uk.betacraft.legacyfix.patch.api.PatchPool;
import uk.betacraft.legacyfix.patch.api.PatchUnapplicableException;

/**
 * Guarantees the game process terminates once the run loop returns or throws.
 * <p>
 * The applet-era games (Classic through Beta) have no reliable exit fallback of
 * their own: Minecraft.main -> startMainThread returns after spawning the
 * non-daemon "Minecraft main thread", and the only System.exit(0) sits in
 * GameWindowListener.windowClosing - an AWT close path unreachable on Android.
 * Without this patch, Quit Game leaves the picture frozen while the JVM waits
 * on the never-dying CommandThread.
 * <p>
 * This trio of hooks (addCatch exit(1), SHUTDOWN_HOOK after the update method,
 * System.exit(0) after run) used to live inside DeAwtPatch, so
 * -Dlf.deawt.disable silently dropped process-exit handling together with the
 * windowing rewrite. It was split out so the two concerns can be toggled
 * independently; DeAwtPatch no longer inserts any of it (single owner).
 * <p>
 * Must stay registered after DeAwtPatch: same-class CtTransformers run in
 * registration order, and the original insertion point was after the
 * setServer/appletMode insertBefore and before the resize instrumentation.
 */
public class ExitAfterRunPatch extends Patch {
    public ExitAfterRunPatch() {
        super("exitAfterRun", "Exits the JVM when the game run loop returns or throws", true);
    }

    @Override
    public void apply(final PatchPool patchPool) throws Exception {
        final String minecraftClassName = GameClasses.findMinecraftClass(patchPool);
        if (minecraftClassName == null) {
            throw new PatchUnapplicableException("No Minecraft class found");
        }

        patchPool.addCtTransformer(minecraftClassName, new CtTransformer() {
            @Override
            public void transform(CtClass ctClass) throws Exception {
                CtMethod runMethod = ctClass.getDeclaredMethod("run");
                CtMethod updateMethod = DeAwtPatch.findUpdateMethod(ctClass, runMethod);
                if (updateMethod == null) {
                    Logger.debug("ExitAfterRunPatch: no run loop shape found, skipping");
                    return;
                }

                boolean hookUpdate = isFinallyBlockEmpty(updateMethod);
                boolean exitAfterRun = updateMethod != runMethod || !hookUpdate;

                runMethod.addCatch("{ $e.printStackTrace(); System.exit(1); throw $e; }",
                    patchPool.getRawClass("java.lang.Throwable"));

                if (hookUpdate) {
                    updateMethod.insertAfter(DeAwtPatch.SHUTDOWN_HOOK, true);
                }

                if (exitAfterRun) {
                    runMethod.insertAfter("System.exit(0);", true);
                }

                Logger.debug("ExitAfterRunPatch: exit hooks installed (hookUpdate=" + hookUpdate
                    + ", exitAfterRun=" + exitAfterRun + ")");
            }
        });
    }

    private boolean isFinallyBlockEmpty(CtMethod method) {
        MethodInfo mi = method.getMethodInfo();
        CodeAttribute ca = mi.getCodeAttribute();
        if (ca == null) return false;

        ExceptionTable et = ca.getExceptionTable();
        if (et == null || et.size() == 0) return false;

        boolean foundFinally = false;
        CodeIterator it = ca.iterator();
        for (int i = 0; i < et.size(); i++) {
            if (et.catchType(i) != 0) continue;

            foundFinally = true;
            int pos = et.handlerPc(i);
            it.move(pos);

            try {
                while (it.hasNext()) {
                    int index = it.next();
                    int opcode = it.byteAt(index);

                    if (opcode == Opcode.ATHROW) {
                        break;
                    }

                    if (opcode == Opcode.INVOKEVIRTUAL || opcode == Opcode.INVOKESTATIC ||
                        opcode == Opcode.INVOKESPECIAL || opcode == Opcode.INVOKEINTERFACE) {
                        return false;
                    }
                }
            } catch (BadBytecode e) {
                break;
            }
        }

        return foundFinally;
    }

    @Override
    public boolean shouldApply(PatchPool patchPool) {
        // Same domain as DeAwtPatch: applet-era games only (Classic..Beta).
        // 1.0+ games reach exit through their own bootstrapping.
        return super.shouldApply(patchPool) &&
            (
                patchPool.getRawClass("com.mojang.minecraft.MinecraftApplet") != null ||
                patchPool.getRawClass("net.minecraft.client.MinecraftApplet") != null
            );
    }
}
