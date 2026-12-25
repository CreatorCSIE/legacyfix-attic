package uk.betacraft.legacyfix.addons.skin64;

import javassist.ClassPool;
import javassist.CtClass;
import javassist.bytecode.ClassFile;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ConstPool;
import javassist.bytecode.FieldInfo;
import javassist.bytecode.MethodInfo;
import uk.betacraft.legacyfix.Agent;
import uk.betacraft.legacyfix.Logger;
import uk.betacraft.legacyfix.addon.Addon;
import uk.betacraft.legacyfix.patch.api.CtTransformer;
import uk.betacraft.legacyfix.patch.api.PatchPool;
import uk.betacraft.legacyfix.patch.api.Transformer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * skin64: teaches classic/indev/infdev clients to render 64x64 skins (left limbs and
 * hat bottoms from the lower half of the sheet) instead of the mirrored 64x32 layout.
 * The pixel proxy cannot do this - those clients have no lower-half UV slots, the left
 * limbs are model-level mirror copies - so the model/UV pipeline itself must be
 * rewritten at load time.
 *
 * Resolution route: STRUCTURAL, not a version table. Obfuscated names drift between
 * adjacent builds (inf-20100627 vs 20100629 differ on four of six pipeline names), so
 * any range/wildcard extrapolation across a family is unsound, and a sparse table
 * would only ever cover hand-pinned ids. Instead, at premain we scan the game jar(s)
 * on java.class.path and resolve the seven pipeline roles from bytecode structure alone:
 *
 *   face   - the only class whose constant pool carries floats 0.0015625 (the 1/640
 *            UV inset), 64.0 and 32.0 together (verified unique across the whole jar);
 *   cube   - declares a field of type face[] and an (II)V constructor (per-box UV
 *            origin); also carries the vertex array, which gives us the vertex type;
 *   model  - declares exactly 7 fields of type cube (head, hat, body, armR, armL,
 *            legR, legL; the left limbs are mirror-UV boxes, quadruped variants
 *            like the sheep model have different counts and drop out here);
 *   render - the unique class whose constant pool fieldrefs touch >= 3 distinct
 *            cube fields of the model (the per-frame box rotation driver:
 *            RenderPlayer in indev/infdev, HumanoidMob in classic), and the model
 *            must additionally be held as 2 or 3 fields by some class (classic
 *            modelCache keeps 2 biped clones, RenderPlayer keeps main/armor/cloak);
 *   base   - superclass of the resolved model;
 *   vertex - the cube's other array field type;
 *   texman - the texture manager: the unique class with a (String)I method whose
 *            body calls ImageIO.read; the 64x32->64x64 sheet upgrade hook is
 *            installed after each read (whitelisted paths only).
 *
 * Surgery: face (v divisor 32.0f -> static lf$vDiv), model (mirror left limbs
 * move to the 1.8 UV band 32,48/16,48 with the ctor bracketing lf$vDiv
 * 64->32), texman (upgradeIfNeeded after ImageIO.read). ec extends fb and adds
 * no boxes, so zombie/skeleton ride along through super().
 *
 * Any ambiguity (0 or >1 candidates for a role) means we refuse to guess: the addon
 * stays inert and the proxy's 64x32 downgrade chain keeps working, which is the
 * correct fallback for unknown/repak jars.
 *
 * VERIFIED rows below are regression expectations from live-verified jars (SHA1 in
 * comments); a resolved set that disagrees with the row for the current lf.version is
 * logged SEVERE and treated as unresolved. Source comments carry no local paths by
 * project discipline - ids + SHA1s are the citation.
 *
 * Opt-in: -Dlf.skin64=true.
 */
public class Skin64Addon extends Addon {

    // {id, jarSha1, base, biped, cube, vertex, face, render, texman} - regression rows only.
    // texman = the texture manager: the unique class with a (String)I method whose body
    // calls ImageIO.read; the upgrade hook is installed there.
    private static final String[][] VERIFIED = {
        {"c0.30_c", "51bc951530207b538596941a6f353f87dfc24233",
            "com.mojang.minecraft.a.b", "com.mojang.minecraft.a.k", "com.mojang.minecraft.a.n",
            "com.mojang.minecraft.a.l", "com.mojang.minecraft.a.i", "com.mojang.minecraft.mob.HumanoidMob",
            "com.mojang.minecraft.b.a"},
        {"c0.24_st_03", "0b387d2087edda894fae4af00de5ac202dbffa7c",
            "com.mojang.minecraft.d.a", "com.mojang.minecraft.d.h", "com.mojang.minecraft.d.j",
            "com.mojang.minecraft.d.i", "com.mojang.minecraft.d.g", "com.mojang.minecraft.mob.HumanoidMob",
            "com.mojang.minecraft.a.a"},
        // era A0 (0.0.18a .. 0.0.23a): single-layer character pipeline, no face
        // class (the UV division lives in the cube's own display-list bake);
        // the render slot pins the applet class holding the player model site
        {"c0.0.23a_01", "b9884f960f2b28a36b34db3447963f1ff4058aa4",
            "java.lang.Object", "com.mojang.minecraft.character.a", "com.mojang.minecraft.character.c",
            "com.mojang.minecraft.character.e", "", "com.mojang.minecraft.k", "com.mojang.minecraft.a.a"},
        {"c0.0.18a_02", "a78468abd491d6c661c000f60d6270a692ba4710",
            "java.lang.Object", "com.mojang.minecraft.character.a", "com.mojang.minecraft.character.d",
            "com.mojang.minecraft.character.e", "", "com.mojang.minecraft.d", "com.mojang.minecraft.a.a"},
        {"in_20100223", "801ce486bb7fd1b43a56bc5d226dfb1370c08678",
            "net.minecraft.client.b.l", "net.minecraft.client.b.h", "net.minecraft.client.b.c",
            "net.minecraft.client.b.j", "net.minecraft.client.b.i", "net.minecraft.client.a.a.g",
            "net.minecraft.client.a.k"},
        {"inf_20100627", "4d31259a71c5886b987b9eca6034ca5552079eed",
            "im", "fa", "bw", "hb", "fr", "dt", "hw"},
        {"inf_20100629", "eb50bce3cb542488b3039aa0f4c3c0ec7595ab24",
            "io", "fb", "bw", "hd", "fs", "dt", "hy"},
        {"inf_20100618", "89eab2c1a353707cc00f074dffba9cb7a4f5e304",
            "net.minecraft.client.b.n", "net.minecraft.client.b.j", "net.minecraft.client.b.d",
            "net.minecraft.client.b.l", "net.minecraft.client.b.k", "net.minecraft.client.a.a.g",
            "net.minecraft.client.a.k"},
        {"inf_20100624", "644c050e846035e06a6637bffa2afee1e5769c8c",
            "net.minecraft.client.b.n", "net.minecraft.client.b.j", "net.minecraft.client.b.d",
            "net.minecraft.client.b.l", "net.minecraft.client.b.k", "net.minecraft.client.a.a.g",
            "net.minecraft.client.a.l"},
        {"inf_20100625_0922", "990b531a26ae8e475032915938763c12cdb2dcf9",
            "net.minecraft.client.b.n", "net.minecraft.client.b.j", "net.minecraft.client.b.d",
            "net.minecraft.client.b.l", "net.minecraft.client.b.k", "net.minecraft.client.a.a.g",
            "net.minecraft.client.a.l"},
        {"inf_20100625_1917", "d9fc6416186e1454945ab135f37c730c7d2c1adc",
            "net.minecraft.client.b.n", "net.minecraft.client.b.j", "net.minecraft.client.b.d",
            "net.minecraft.client.b.l", "net.minecraft.client.b.k", "net.minecraft.client.a.a.h",
            "net.minecraft.client.a.l"},
        {"inf_20100630_1340", "121fff417950ad72005ca4d882ca6269e874547b",
            "it", "fg", "bz", "hi", "fw", "dx", "id"},
        {"inf_20100630_1835", "88c1931650b0e5be349017e124a7785a745111e9",
            "it", "fg", "bz", "hi", "fw", "dx", "id"},
        // era A through Alpha 1.2.6: external rotation driver, direct ImageIO.read
        {"a1.2.6", "a68c817afd6c05c253ba5462287c2c19bbb57935",
            "gm", "dc", "ka", "ew", "nc", "ce", "fu"},
        // era B (a1.1.3 .. b1.7.3): rotation driven inside the model class, the
        // decode sits behind a private (InputStream)BufferedImage helper, and the
        // Beta biped carries 9 boxes (cloak+ears prepended)
        {"b1.5", "f5ce1699cd728213c21054fa2f1490d162b002b4",
            "jt", "ex", "ot", "hm", "sv", "dk", "ip"},
        {"b1.7.3", "43db9b498cb67058d2e12d394e6507722e71bb45",
            "ko", "fh", "ps", "ib", "tz", "ds", "ji"},
        // era C (b1.8 .. 1.0.0-rc2): ModelRenderer pipeline, no face class -
        // UV division moved to per-box textureHeight; vertex/face absent (empty)
        {"b1.8", "3139e9c29b2c74f59ea04de760ac2af5bc21b410",
            "fo", "rx", "yn", "", "", "qz", "ur"},
        {"1.0.0_rc2_1633", "9e04e60eef3fb4657b406dcb3ad5e3a675ecf6af",
            "gt", "va", "pe", "", "", "ua", "yf"},
    };

    private static final float[] FACE_FLOATS = {0.0015625f, 64.0f, 32.0f};

    public void patch(PatchPool pool) throws Exception {
        if (!Agent.getBooleanSetting("lf.skin64", false)) {
            return;
        }

        Map<String, byte[]> classes = collectClasses();
        if (classes.isEmpty()) {
            Logger.info("[skin64] no game classes found on java.class.path, staying inert.");
            return;
        }

        ClassPool parser = new ClassPool(true);
        ClassFile[] files = new ClassFile[classes.size()];
        String[] names = new String[classes.size()];
        int n = 0;
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            try {
                CtClass c = parser.makeClass(new ByteArrayInputStream(e.getValue()));
                files[n] = c.getClassFile();
                names[n] = e.getKey();
                n++;
            } catch (Throwable t) {
                // not a parseable class file; irrelevant for the scan
            }
        }

        String[] roles = resolveRoles(files, names, n);
        if (roles == null) {
            // some core anchor was ambiguous/unmatched: stay fully inert, no
            // transformer is registered (all-or-nothing gate)
            return;
        }
        String base = roles[0], model = roles[1], cube = roles[2], vertex = roles[3];
        String face = roles[4], render = roles[5], texman = roles[6];
        final String converter = roles[7];
        final String era = roles[8];

        Object version = Agent.getSettings().get("lf.version");
        if (version != null) {
            String id = String.valueOf(version).replace('-', '_');
            for (int i = 0; i < VERIFIED.length; i++) {
                if (VERIFIED[i][0].equals(id)) {
                    String[] want = VERIFIED[i];
                    if (!eqRow(want[2], base) || !eqRow(want[3], model) || !eqRow(want[4], cube)
                        || !eqRow(want[5], vertex) || !eqRow(want[6], face) || !eqRow(want[7], render)
                        || !eqRow(want[8], texman)) {
                        Logger.error("skin64: resolution contradicts the live-verified row for "
                            + want[0] + " (sha1 " + want[1] + ") - jar differs, staying inert.");
                        return;
                    }
                    Logger.info("[skin64] matches verified row " + want[0] + " (" + want[1] + ").");
                    break;
                }
            }
        }

        // Slim route viability is decided here, from the raw bytes: the render
        // class loads BEFORE the model class (the model is only resolved when
        // the render ctor runs), so the two transformers cannot coordinate via
        // runtime state - the render patch may only be registered when we know
        // the model surgery will actually add the (FFI)V ctor.
        Float slimSecond = null;
        int modelAt = -1, renderAt = -1, cubeAt = -1;
        for (int i = 0; i < n; i++) {
            if (names[i].equals(model)) {
                modelAt = i;
            } else if (render != null && names[i].equals(render)) {
                renderAt = i;
            } else if (names[i].equals(cube)) {
                cubeAt = i;
            }
        }
        // slim needs the Era A/B (FF)V/(F)V ctor pair; era C's renderer has no
        // such shape and stays skeleton-only by design. Classic (pre-indev)
        // clients have no (FF)V at all - the (F)V IS the full ctor and the
        // models are built in holder-class ctor/<clinit> sites instead of a
        // render ctor, so the classic gate only runs when the indev plan fails.
        String[] slimHolders = null;
        if (!"C".equals(era) && !"A0".equals(era) && modelAt >= 0 && renderAt >= 0) {
            slimSecond = slimPlan(files[modelAt], files[renderAt], model, cube);
        }
        if (slimSecond == null && !"C".equals(era) && !"A0".equals(era) && modelAt >= 0) {
            slimHolders = slimPlanClassic(files, names, n, model, cube);
        }
        boolean slimA0 = "A0".equals(era) && modelAt >= 0 && renderAt >= 0 && a0SlimPlan(files[modelAt], cube);

        // Bake-conflict pre-check: layersPlan mirrors modelSurgery's A-route
        // detection on the raw bytes. When the five real 3D layer boxes will be
        // armed, the client samples the 1.8 layer bands itself, so the proxy
        // must NOT bake them onto the base bands (double render). Era C/A0 never
        // arm the boxes, so the bake stays a user opt-in there.
        boolean layersArmed = !"C".equals(era) && !"A0".equals(era)
            && modelAt >= 0 && cubeAt >= 0
            && Skin64Surgery.layersPlan(files[modelAt], files[cubeAt], model, cube);

        // Handover to the proxy: the client will read the full sheet, so drop the
        // downgrade switches before SkinUtils snapshots them. Bottom-face rotation
        // STAYS - the face surgery only moves the left limbs to their own UV band,
        // the client's bottom-quad orientation convention is unchanged, so natively
        // 64x64 sheets still need the pixel rotation (SkinUtils.rotateBottomLower).
        // overlayOuterBodyToBase stays as a user opt-in only while the model has
        // no layer boxes beyond the hat; with the boxes armed it is dropped below
        // (SkinUtils.overlayLayers64 would bake the layer bands onto the base
        // bands AND the model would render them as shells). Alex->Steve must NOT
        // run on the skin64 path: the armed client renders slim natively, and the
        // steve bake shifts the 3px arm bands (SkinUtils.getFixedSkin SKIN64
        // branch). The pre-0.24 head-layer merge stays. Capes need nothing: 64x32
        // in every era.
        Agent.removeSetting("lf.proxy.serveAs64x32");
        // The alpha-tested shells are live-verified across the whole era A range:
        // indev (in-20100223) and classic c0.30 both discard transparent shell
        // pixels correctly once the bracket enables the RIGHT constant. The
        // earlier "classic paints black under an armed test" reading was a
        // byte-code typo (GL_ALPHA_TEST is 3008/0x0BC0, not 3024/GL_DITHER):
        // the bracket had been toggling dithering, never the alpha test, so the
        // shells wrote their RGB=0 transparent cells straight to the colour
        // buffer. With that fixed, every era-A jar with the five layer boxes
        // armed (layersArmed implies the structural layersPlan pre-check
        // passed) runs GL_ALPHA_TEST around the layer lines; the texture-side
        // empty-band fill is now only a fallback for unknown/unverified jars
        // where the bracket is not armed (SkinUtils gate + surgery).
        boolean alphaTest = layersArmed && !"false".equals(System.getProperty("lf.skin64.alphaTest"));
        if (layersArmed) {
            Agent.removeSetting("lf.proxy.overlayOuterBodyToBase");
            if (alphaTest) {
                // the surgery brackets the layer render lines with GL_ALPHA_TEST,
                // so transparent shell pixels are discarded natively and the
                // texture-side empty-band fill is not needed (SkinUtils gate).
                Agent.setSetting("lf.skin64.alphaTest", true);
            }
            Logger.info("[skin64] 5 layer boxes armed: overlayOuterBodyToBase dropped (bake would double-render the layer bands).");
        }
        Agent.setSetting("lf.skin64.active", true);
        if ("C".equals(era)) {
            // b1.8+ reads the true 1.8 sheet: its bottom-quad UVs already follow
            // the modern convention, so the proxy must not run the classic
            // bottom rotation for these clients.
            Agent.setSetting("lf.skin64.modern", true);
        }

        // The real surgery. face: v-divisor 32.0f -> static field (default 32.0f,
        // so every unbracketed model is byte-for-byte unchanged). model (fb): the
        // two mirror boxes get their own UV origins (32,48)/(16,48), mirror flag
        // cleared, and the ctor brackets box construction with 64.0f/32.0f writes.
        // texman: every ImageIO.read is followed by SkinUtils.upgradeIfNeeded,
        // which only touches whitelisted 64x32 sheets. cube/render keep the
        // load-time confirmation log (the scan proved them from the same bytes).
        if ("A0".equals(era)) {
            // single-layer character pipeline: the v divisor lives in the cube's
            // display-list bake (global 32->64, the texman whitelist guarantees
            // 64-tall sheets), the left boxes move by pivot sign, and the slim
            // width rides the applet's model ctor site.
            pool.addCtTransformer(cube, Skin64Surgery.a0CubeSurgery());
            pool.addCtTransformer(model, Skin64Surgery.a0ModelSurgery(cube, slimA0 ? 1 : 0));
            pool.addCtTransformer(texman, texmanSurgery());
            if (converter != null) {
                pool.addCtTransformer(converter, Skin64Surgery.converterSurgery());
            }
            if (slimA0) {
                pool.addCtTransformer(render, Skin64Surgery.a0HolderSurgery(model));
                Logger.info("[skin64] slim route armed (A0): " + model + " gains (I)V, ctor site in " + render + ".");
            } else {
                Logger.info("[skin64] A0 slim anchors absent, player models stay 4px.");
            }
            return;
        }
        if (!"C".equals(era)) {
            pool.addCtTransformer(face, faceSurgery());
            pool.addCtTransformer(model, modelSurgery(face, cube,
                slimSecond != null ? 1 : (slimHolders != null ? 2 : 0), alphaTest));
            // transitive model descendants that build limb boxes in their own
            // ctor (beta ModelSkeleton) bake outside the model ctor's vDiv
            // bracket - register the same bracket for them (no-op otherwise)
            java.util.HashSet known = new java.util.HashSet();
            known.add(model);
            ArrayList subs = new ArrayList();
            boolean grew = true;
            while (grew) {
                grew = false;
                for (int i = 0; i < n; i++) {
                    String sn = files[i].getSuperclass();
                    if (sn != null && known.contains(sn) && !known.contains(names[i])) {
                        known.add(names[i]);
                        subs.add(names[i]);
                        grew = true;
                    }
                }
            }
            for (int i = 0; i < subs.size(); i++) {
                pool.addCtTransformer((String) subs.get(i),
                    Skin64Surgery.subClassSurgery(model, cube, face));
            }
        } else {
            // era C slim route: RenderPlayer's grow-0 ctor site rides the
            // (FI)V copies added to the biped; armor models (grow 0.5/1.0)
            // keep the untouched 4px ctors. The proxy drops the slim->steve
            // bake when this flag is set (lf.skin64.eraCslim).
            boolean slimC = false;
            ClassFile baseCf = null;
            if (renderAt >= 0) {
                for (int i = 0; i < n; i++) {
                    if (base.equals(names[i])) {
                        baseCf = files[i];
                        break;
                    }
                }
                slimC = Skin64Surgery.eraCRendererPlan(files[renderAt], baseCf, model, base);
            }
            if (slimC) {
                Agent.setSetting("lf.skin64.eraCslim", true);
            }
            // era C native models only carry the hat shell - the body/arm/leg
            // overlays of a 1.8 sheet would vanish. Inject the five real 3D
            // layer boxes (independent gate: -Dlf.skin64.eraClayers=false).
            boolean layersC = Agent.getBooleanSetting("lf.skin64.eraClayers", true);
            pool.addCtTransformer(model, Skin64Surgery.modelSurgeryC(cube, slimC, layersC));
            if (layersC) {
                // first-person sleeve: RenderPlayer.renderArm draws the armR box
                // directly, bypassing the model render method where the shell
                // lines live; fpArmSurgeryC re-derives the layer plan from the
                // raw model bytes and skips cleanly when the anchors are absent.
                pool.addCtTransformer(render, Skin64Surgery.fpArmSurgeryC(model, cube));
            }
            if (slimC) {
                pool.addCtTransformer(render, Skin64Surgery.renderCSlimSurgery(model, base));
                Logger.info("[skin64] era C slim route armed: " + model
                    + " gains (FFI)V/(FI)V, grow-0 sites in " + render + ".");
            } else {
                Logger.info("[skin64] era C slim anchors absent, player models stay 4px (steve bake).");
            }
            // era C limb-rebuild subclasses (ModelSkeleton): the same shape
            // scan the era-A/B pass runs, feeding modelSubSurgeryC instead of
            // the vDiv bracket. getSuperclass may hand back either form in
            // this fork - compare dots, the era-A lesson.
            java.util.HashSet known = new java.util.HashSet();
            known.add(model);
            ArrayList subs = new ArrayList();
            boolean grew = true;
            while (grew) {
                grew = false;
                for (int i = 0; i < n; i++) {
                    String sn = files[i].getSuperclass();
                    if (sn != null) {
                        sn = sn.replace('/', '.');
                        if (known.contains(sn) && !known.contains(names[i])) {
                            known.add(names[i]);
                            subs.add(names[i]);
                            grew = true;
                        }
                    }
                }
            }
            for (int i = 0; i < subs.size(); i++) {
                pool.addCtTransformer((String) subs.get(i),
                    Skin64Surgery.modelSubSurgeryC(cube, base));
            }
        }
        pool.addCtTransformer(texman, texmanSurgery());
        if (converter != null) {
            pool.addCtTransformer(converter, Skin64Surgery.converterSurgery());
        }
        pool.addTransformer(confirm(cube, "cube"));
        if (render != null) {
            pool.addTransformer(confirm(render, "render"));
        }
        if (slimSecond != null) {
            pool.addCtTransformer(render, renderSurgery(model, cube, base, slimSecond.floatValue()));
            if (layersArmed) {
                // indev/Alpha first-person arm (0223 .. infdev/Alpha 1.0.x):
                // RenderPlayer.drawFirstPersonHand renders the rightArm box
                // directly, bypassing the model render method with the shell
                // lines; wire the sleeve at that site. Alpha 1.1.x has no
                // direct tail and the site scan skips it cleanly.
                pool.addCtTransformer(render, Skin64Surgery.fpHandSurgery(model, cube, face));
            }
            Logger.info("[skin64] slim route armed: " + model + " gains (FFI)V, 3 ctor sites in " + render + ".");
        } else if (slimHolders != null) {
            StringBuffer hs = new StringBuffer();
            for (int i = 0; i < slimHolders.length; i++) {
                if (i > 0) {
                    hs.append(", ");
                }
                hs.append(slimHolders[i]);
                pool.addCtTransformer(slimHolders[i], Skin64Surgery.classicSlimSurgery(model, cube));
                if (layersArmed) {
                    // classic first-person arm (c0.30 family): the holder renders
                    // the leftArm cube directly, bypassing the model render method
                    // with the shell lines; wire the sleeve at that site. Holder
                    // classes without the site skip cleanly (indev/Alpha render
                    // their FP arm through the render role - see fpHandSurgery).
                    pool.addCtTransformer(slimHolders[i], Skin64Surgery.fpArmSurgery(model, cube, face));
                }
            }
            Logger.info("[skin64] slim route armed (classic): " + model + " gains (FI)V, ctor sites in " + hs + ".");
        } else {
            Logger.info("[skin64] slim anchors absent, player models stay 4px.");
            if (layersArmed && render != null && face != null && !face.isEmpty()) {
                // era B (beta 1.5 .. 1.7.3): no slim anchors, but RenderPlayer.
                // drawFirstPersonHand ends with the same direct rightArm render(f)
                // tail - the sleeve bracket applies; beta's armor models hide
                // their shells through the initLayers grow!=0 gate instead of a
                // per-frame renderSurgery hook.
                pool.addCtTransformer(render, Skin64Surgery.fpHandSurgery(model, cube, face));
            }
        }
    }

    /**
     * Structural role resolution - the single source of truth shared by patch()
     * and the sweep harness. Every core role must match EXACTLY one class in the
     * jar; 0 or >1 matches returns null and the caller must stay fully inert:
     * pinning a wrong class in an unknown jar is worse than not pinning, and a
     * partially-armed jar is worse than a fully inert one. The converter role is
     * optional: null means the download pipeline needs no neutralization (the
     * 64x32 crop signature is absent or ambiguous, never guessed).
     *
     * Returns {base, model, cube, vertex, face, render, texman, converter, era}.
     */
    static String[] resolveRoles(ClassFile[] files, String[] names, int n) {
        // face: unique float triple
        ArrayList faceIdx = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (hasFloats(files[i].getConstPool())) {
                faceIdx.add(new Integer(i));
            }
        }

        if (faceIdx.size() == 0) {
            String[] a0 = resolveA0(files, names, n);
            if (a0 != null) {
                return a0;
            }
            return resolveEraC(files, names, n);
        }
        if (faceIdx.size() != 1) {
            Logger.info("[skin64] face anchor matched " + faceIdx.size() + " classes - not the classic/indev/infdev pipeline, staying inert.");
            return null;
        }
        String face = names[((Integer) faceIdx.get(0)).intValue()];
        String faceDesc = "[L" + face.replace('.', '/') + ";";

        // cube: face[] field + (II)V ctor; vertex = its other array field type
        ArrayList cubeIdx = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (hasField(files[i], faceDesc) && hasCtor(files[i], "(II)V")) {
                cubeIdx.add(new Integer(i));
            }
        }
        if (cubeIdx.size() != 1) {
            Logger.info("[skin64] cube anchor matched " + cubeIdx.size() + " classes, refusing to guess.");
            return null;
        }
        int cubeAt = ((Integer) cubeIdx.get(0)).intValue();
        String cube = names[cubeAt];
        String cubeDesc = "L" + cube.replace('.', '/') + ";";
        String vertex = otherArrayType(files[cubeAt], faceDesc);

        // model: >= 5 cube fields (pool), biped: 7 (classic/Alpha) or 9 (Beta)
        // + holder(2|3) + unique driver
        ArrayList modelIdx = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (countFields(files[i], cubeDesc) >= 5) {
                modelIdx.add(new Integer(i));
            }
        }
        if (modelIdx.isEmpty()) {
            Logger.info("[skin64] no model candidate (>=5 cube fields) found, staying inert.");
            return null;
        }

        ArrayList chosen = new ArrayList();
        for (int mi = 0; mi < modelIdx.size(); mi++) {
            int idx = ((Integer) modelIdx.get(mi)).intValue();
            if (countFields(files[idx], cubeDesc) != 7) {
                continue;
            }
            String m = names[idx];
            String mDesc = "L" + m.replace('.', '/') + ";";
            int holders = 0;
            for (int i = 0; i < n; i++) {
                int c = countFields(files[i], mDesc);
                if (c == 2 || c == 3) {
                    holders++;
                }
            }
            if (holders == 0) {
                continue;
            }
            String drv = null;
            for (int i = 0; i < n; i++) {
                if (names[i].equals(m)) {
                    continue;
                }
                if (distinctBoxRefs(files[i], m, cubeDesc) >= 3) {
                    if (drv != null) {
                        drv = null;
                        break;
                    }
                    drv = names[i];
                }
            }
            if (drv != null) {
                chosen.add(m + "|" + drv);
            }
        }

        String era = "A";
        String model = null, render = null;
        if (chosen.size() == 1) {
            String[] pr = ((String) chosen.get(0)).split("\\|");
            model = pr[0];
            render = pr[1];
        } else if (chosen.size() == 0) {
            // Era B (a1.1.3 .. b1.7.3): rotation is driven inside the model
            // class, so there is no external render to pin. The player model is
            // the unique 7/9-field class with the classic mirror pair; the
            // render role is informational here (unique 2|3-field holder, may
            // stay null - nothing is registered against it).
            era = "B";
            ArrayList bips = new ArrayList();
            for (int mi = 0; mi < modelIdx.size(); mi++) {
                int idx = ((Integer) modelIdx.get(mi)).intValue();
                int fc = countFields(files[idx], cubeDesc);
                if ((fc == 7 || fc == 9) && Skin64Surgery.eraBBiped(files[idx], cube)) {
                    bips.add(names[idx]);
                }
            }
            if (bips.size() != 1) {
                Logger.info("[skin64] era B biped anchor matched " + bips.size()
                    + " classes, refusing to guess, staying inert.");
                return null;
            }
            model = (String) bips.get(0);
            String mDesc = "L" + model.replace('.', '/') + ";";
            int holderN = 0;
            for (int i = 0; i < n; i++) {
                int c = countFields(files[i], mDesc);
                if (c == 2 || c == 3) {
                    holderN++;
                    render = names[i];
                }
            }
            if (holderN != 1) {
                render = null; // ambiguous holder: the render role is log-only in era B
            }
        } else {
            Logger.info("[skin64] biped/render resolution matched " + chosen.size()
                + " candidates, refusing to guess, staying inert.");
            return null;
        }
        String base = null;
        for (int i = 0; i < n; i++) {
            if (names[i].equals(model)) {
                base = files[i].getSuperclass();
                if (base != null) {
                    base = base.replace('/', '.');
                }
                break;
            }
        }

        // texman: A shape first (direct ImageIO.read in the (String)I body);
        // Alpha 1.2.2+/Beta moved the decode behind a private (InputStream)
        // BufferedImage helper - fall back to the B anchor there.
        ArrayList texIdx = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (isTexman(files[i])) {
                texIdx.add(new Integer(i));
            }
        }
        String texman = null;
        if (texIdx.size() == 1) {
            texman = names[((Integer) texIdx.get(0)).intValue()];
        } else {
            texIdx = new ArrayList();
            for (int i = 0; i < n; i++) {
                if (isTexmanB(files[i])) {
                    texIdx.add(new Integer(i));
                }
            }
            if (texIdx.size() != 1) {
                Logger.info("[skin64] texman anchor matched " + texIdx.size()
                    + " classes (A and B), refusing to guess, staying inert.");
                return null;
            }
            texman = names[((Integer) texIdx.get(0)).intValue()];
        }

        String converter = resolveConverter(files, names, n);

        Logger.info("[skin64] resolved by structure (era " + era + "): base=" + base + " biped=" + model
            + " cube=" + cube + " vertex=" + vertex + " face=" + face + " render=" + render
            + " texman=" + texman + " converter=" + (converter != null ? converter : "none"));

        return new String[]{base, model, cube, vertex, face, render, texman, converter, era};
    }

    /**
     * Era A0 (0.0.18a .. 0.0.23a): the single-layer character pipeline. No class
     * carries the face float triple (the UV division lives inside the cube's own
     * display-list bake), so the era A anchor is absent. Anchors: cube = the
     * unique class with an (II)V ctor, an (FFFIII)V addBox and both the
     * 64.0f-fdiv and 32.0f-fdiv sites; model = the unique 6-cube-field class
     * whose ctor builds 6 boxes; holder (render slot) = the unique class with
     * exactly one "new model; invokespecial &lt;init&gt;:()V" site in a ctor (the
     * applet; the Zombie static site lives in &lt;clinit&gt; and is left alone);
     * texman = the existing A anchor. Any ambiguity returns null and the caller
     * falls through to era C.
     */
    private static String[] resolveA0(ClassFile[] files, String[] names, int n) {
        try {
            ArrayList cubeIdx = new ArrayList();
            for (int i = 0; i < n; i++) {
                if (isA0Cube(files[i])) {
                    cubeIdx.add(new Integer(i));
                }
            }
            if (cubeIdx.size() != 1) {
                return null;
            }
            int cubeAt = ((Integer) cubeIdx.get(0)).intValue();
            String cube = names[cubeAt];
            String cubeDesc = "L" + cube.replace('.', '/') + ";";

            ArrayList modelIdx = new ArrayList();
            for (int i = 0; i < n; i++) {
                if (countFields(files[i], cubeDesc) == 6 && hasA0ModelCtor(files[i], cube)) {
                    modelIdx.add(new Integer(i));
                }
            }
            if (modelIdx.size() != 1) {
                return null;
            }
            String model = names[((Integer) modelIdx.get(0)).intValue()];

            // vertex: the cube array field whose element type declares (FFFFF)V
            String vertex = null;
            Iterator fs = files[cubeAt].getFields().iterator();
            while (fs.hasNext()) {
                FieldInfo fi = (FieldInfo) fs.next();
                String d = fi.getDescriptor();
                if (d.length() == 0 || d.charAt(0) != '[') {
                    continue;
                }
                String el = d.substring(1);
                if (el.length() > 1 && el.charAt(0) == 'L' && el.charAt(el.length() - 1) == ';') {
                    el = el.substring(1, el.length() - 1);
                }
                el = el.replace('/', '.');
                for (int i = 0; i < n; i++) {
                    if (names[i].equals(el) && hasCtor(files[i], "(FFFFF)V")) {
                        vertex = el;
                        break;
                    }
                }
            }
            if (vertex == null) {
                return null;
            }

            ArrayList holderIdx = new ArrayList();
            for (int i = 0; i < n; i++) {
                if (names[i].equals(model)) {
                    continue;
                }
                if (countA0Sites(files[i], model) == 1) {
                    holderIdx.add(new Integer(i));
                }
            }
            if (holderIdx.size() != 1) {
                return null;
            }
            String holder = names[((Integer) holderIdx.get(0)).intValue()];

            String base = null;
            for (int i = 0; i < n; i++) {
                if (names[i].equals(model)) {
                    base = files[i].getSuperclass();
                    if (base != null) {
                        base = base.replace('/', '.');
                    }
                    break;
                }
            }

            ArrayList texIdx = new ArrayList();
            for (int i = 0; i < n; i++) {
                if (isTexman(files[i])) {
                    texIdx.add(new Integer(i));
                }
            }
            if (texIdx.size() != 1) {
                return null;
            }
            String texman = names[((Integer) texIdx.get(0)).intValue()];

            String converter = resolveConverter(files, names, n);

            Logger.info("[skin64] resolved by structure (era A0): base=" + base + " model=" + model
                + " cube=" + cube + " vertex=" + vertex + " holder=" + holder + " texman=" + texman
                + " converter=" + (converter != null ? converter : "none"));
            return new String[]{base, model, cube, vertex, null, holder, texman, converter, "A0"};
        } catch (Exception e) {
            return null;
        }
    }

    /** A0 cube: (II)V ctor + (FFFIII)V addBox + both UV divisor sites (64.0f and 32.0f fdiv). */
    private static boolean isA0Cube(ClassFile cf) {
        try {
            if (!hasCtor(cf, "(II)V")) {
                return false;
            }
            boolean add = false;
            Iterator ms = cf.getMethods().iterator();
            while (ms.hasNext()) {
                if ("(FFFIII)V".equals(((MethodInfo) ms.next()).getDescriptor())) {
                    add = true;
                    break;
                }
            }
            if (!add) {
                return false; // descriptor-only early exit: era C jars never reach the code scan
            }
            int u = 0, v = 0;
            ms = cf.getMethods().iterator();
            while (ms.hasNext()) {
                CodeAttribute ca = ((MethodInfo) ms.next()).getCodeAttribute();
                if (ca != null) {
                    int[] c = countDivSites(ca, cf.getConstPool());
                    u += c[0];
                    v += c[1];
                }
            }
            return u >= 1 && v >= 1;
        } catch (Exception e) {
            return false;
        }
    }

    /** {64.0f-fdiv, 32.0f-fdiv} site counts in one code attribute. */
    private static int[] countDivSites(CodeAttribute ca, ConstPool cp) throws Exception {
        int[] out = new int[2];
        CodeIterator ci = ca.iterator();
        int prev = -1;
        while (ci.hasNext()) {
            int p = ci.next();
            int op = ci.byteAt(p);
            if (op == 110 && prev >= 0) {
                out[prev]++;
            }
            prev = -1;
            int idx = -1;
            if (op == 18) {
                idx = ci.signedByteAt(p + 1) & 0xFF;
            } else if (op == 19) {
                idx = ci.u16bitAt(p + 1);
            }
            if (idx >= 0 && cp.getTag(idx) == ConstPool.CONST_Float) {
                float f = cp.getFloatInfo(idx);
                if (f == 64.0f) {
                    prev = 0;
                } else if (f == 32.0f) {
                    prev = 1;
                }
            }
        }
        return out;
    }

    /** A0 model ctor: a constructor building exactly 6 cube boxes. */
    private static boolean hasA0ModelCtor(ClassFile cf, String cube) {
        try {
            ConstPool cp = cf.getConstPool();
            Iterator ms = cf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (mi.isConstructor() && mi.getCodeAttribute() != null
                    && countBoxInits(cp, mi.getCodeAttribute(), cube) == 6) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** A0 model ctor sites in ctors only: new model; dup; invokespecial model.&lt;init&gt;:()V. */
    private static int countA0Sites(ClassFile cf, String model) {
        int c = 0;
        try {
            ConstPool cp = cf.getConstPool();
            Iterator ms = cf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!mi.isConstructor() || mi.getCodeAttribute() == null) {
                    continue;
                }
                c += Skin64Surgery.a0Sites(mi.getCodeAttribute(), cp, model).size();
            }
        } catch (Exception e) {
            return -1;
        }
        return c;
    }

    /** A0 slim viability: the surgical-shape ctor carries 2 arm width sites and the +-5/2/0 pivot pair. */
    private static boolean a0SlimPlan(ClassFile mcf, String cube) {
        try {
            ConstPool cp = mcf.getConstPool();
            Iterator ms = mcf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (mi.isConstructor() && mi.getCodeAttribute() != null
                    && countBoxInits(cp, mi.getCodeAttribute(), cube) == 6) {
                    return Skin64Surgery.a0ArmWidthSites(cp, mi.getCodeAttribute(), cube).size() == 2
                        && Skin64Surgery.armRotYLoads(cp, mi.getCodeAttribute(), cube).size() == 2;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Era C (b1.8 .. 1.0.0-rc2): the ModelRenderer pipeline. No face class
     * carries the 1/640 float triple any more; UV division moved to per-box
     * textureWidth/textureHeight floats. Anchors: unique ModelRenderer (cube),
     * unique 9-field class with the verified ctor shape (model), unique 3-field
     * holder (render = RenderPlayer), texman B, converter optional.
     */
    private static String[] resolveEraC(ClassFile[] files, String[] names, int n) {
        ArrayList cubeC = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (isModelRenderer(files[i])) {
                cubeC.add(names[i]);
            }
        }
        if (cubeC.size() != 1) {
            Logger.info("[skin64] no classic face and no unique ModelRenderer (" + cubeC.size()
                + " candidates) - not a supported pipeline, staying inert.");
            return null;
        }
        String cube = (String) cubeC.get(0);
        String cubeDesc = "L" + cube.replace('.', '/') + ";";

        ArrayList models = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (countFields(files[i], cubeDesc) == 9 && Skin64Surgery.eraCSites(files[i], cube) != null) {
                models.add(names[i]);
            }
        }
        if (models.size() != 1) {
            Logger.info("[skin64] era C biped anchor matched " + models.size()
                + " classes, refusing to guess, staying inert.");
            return null;
        }
        String model = (String) models.get(0);
        String mDesc = "L" + model.replace('.', '/') + ";";

        ArrayList holders = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (countFields(files[i], mDesc) == 3) {
                holders.add(names[i]);
            }
        }
        if (holders.size() != 1) {
            Logger.info("[skin64] era C render anchor matched " + holders.size()
                + " classes, refusing to guess, staying inert.");
            return null;
        }
        String render = (String) holders.get(0);

        String base = null;
        for (int i = 0; i < n; i++) {
            if (names[i].equals(model)) {
                base = files[i].getSuperclass();
                if (base != null) {
                    base = base.replace('/', '.');
                }
                break;
            }
        }

        ArrayList texIdx = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (isTexmanB(files[i])) {
                texIdx.add(new Integer(i));
            }
        }
        if (texIdx.size() != 1) {
            Logger.info("[skin64] era C texman anchor matched " + texIdx.size()
                + " classes, refusing to guess, staying inert.");
            return null;
        }
        String texman = names[((Integer) texIdx.get(0)).intValue()];
        String converter = resolveConverter(files, names, n);

        Logger.info("[skin64] resolved by structure (era C): base=" + base + " biped=" + model
            + " renderer=" + cube + " render=" + render + " texman=" + texman
            + " converter=" + (converter != null ? converter : "none"));

        return new String[]{base, model, cube, null, null, render, texman, converter, "C"};
    }

    private static String resolveConverter(ClassFile[] files, String[] names, int n) {
        ArrayList convIdx = new ArrayList();
        for (int i = 0; i < n; i++) {
            if (isSkinConverter(files[i])) {
                convIdx.add(i);
            }
        }
        return convIdx.size() == 1 ? names[((Integer) convIdx.get(0)).intValue()] : null;
    }

    // ---- surgery ----
    // The javassist surgery bodies live in Skin64Surgery (same package); the
    // structural scan and the transformer registration above stay here. These
    // thin delegates keep the original entry points - and the reflection-based
    // test hooks that look them up on Skin64Addon - working unchanged.

    private CtTransformer faceSurgery() {
        return Skin64Surgery.faceSurgery();
    }

    private CtTransformer modelSurgery(final String face, final String cube, final int slim, final boolean alphaTest) {
        return Skin64Surgery.modelSurgery(face, cube, slim, alphaTest);
    }

    private CtTransformer modelSurgeryC(final String cube) {
        return Skin64Surgery.modelSurgeryC(cube);
    }

    private CtTransformer texmanSurgery() {
        return Skin64Surgery.texmanSurgery();
    }

    private CtTransformer renderSurgery(final String model, final String cube, final String base, final float secondFloat) {
        return Skin64Surgery.renderSurgery(model, cube, base, secondFloat);
    }

    private CtTransformer fpArmSurgery(final String model, final String cube, final String face) {
        return Skin64Surgery.fpArmSurgery(model, cube, face);
    }

    // ---- slim route anchors ----

    /**
     * Premain slim viability: model needs a 7-box (FF)V ctor with exactly two
     * arm width sites, a (F)V ctor delegating to it as this(f, &lt;const&gt;),
     * and the render ctor must call model(F)V exactly three times. Returns the
     * delegated constant (inlined at the patched sites) or null to stay off.
     */
    private static Float slimPlan(ClassFile modelCf, ClassFile renderCf, String model, String cube) {
        try {
            MethodInfo full = null, deleg = null;
            Iterator ms = modelCf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!mi.isConstructor() || mi.getCodeAttribute() == null) {
                    continue;
                }
                if ("(FF)V".equals(mi.getDescriptor())) {
                    full = mi;
                } else if ("(F)V".equals(mi.getDescriptor())) {
                    deleg = mi;
                }
            }
            if (full == null || deleg == null) {
                return null;
            }
            // Era A bipeds bake 7 boxes; era B (beta 1.5..1.7.3) prepends
            // cloak+ears for 9. The arm-width/deleg/ctor-site gates below
            // keep a non-player 9-box model from passing.
            if (countBoxInits(full.getConstPool(), full.getCodeAttribute(), cube) != 7
                && countBoxInits(full.getConstPool(), full.getCodeAttribute(), cube) != 9) {
                return null;
            }
            if (armWidthSites(full.getConstPool(), full.getCodeAttribute(), cube).size() != 2) {
                return null;
            }
            float second = delegSecondFloat(deleg);
            if (Float.isNaN(second)) {
                return null;
            }
            if (countModelCtorSites(renderCf, model, "(F)V") != 3) {
                return null;
            }
            return new Float(second);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Classic (pre-indev) slim viability: the model has no (FF)V ctor - the
     * (F)V IS the full 7-box ctor with exactly two arm width sites - and the
     * player models are built at "new model; &lt;const grow&gt;; invokespecial
     * model.&lt;init&gt;:(F)V" sites inside holder ctors/&lt;clinit&gt; (the
     * classic model cache, HumanoidMob statics, the applet's dead store).
     * Gate: 1..3 such sites jar-wide, all with a constant grow. Returns the
     * holder class names or null to stay off.
     */
    private static String[] slimPlanClassic(ClassFile[] files, String[] names, int n, String model, String cube) {
        try {
            ClassFile mcf = null;
            for (int i = 0; i < n; i++) {
                if (model.equals(names[i])) {
                    mcf = files[i];
                    break;
                }
            }
            if (mcf == null) {
                return null;
            }
            MethodInfo full = null;
            Iterator ms = mcf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!mi.isConstructor() || mi.getCodeAttribute() == null) {
                    continue;
                }
                if ("(FF)V".equals(mi.getDescriptor())) {
                    return null; // the indev pair shape - not the classic route
                }
                if ("(F)V".equals(mi.getDescriptor())) {
                    full = mi;
                }
            }
            if (full == null) {
                return null;
            }
            ConstPool mcp = mcf.getConstPool();
            if (countBoxInits(mcp, full.getCodeAttribute(), cube) != 7) {
                return null;
            }
            if (Skin64Surgery.armWidthSites(mcp, full.getCodeAttribute(), cube).size() != 2) {
                return null;
            }
            ArrayList holders = new ArrayList();
            int total = 0;
            for (int i = 0; i < n; i++) {
                if (model.equals(names[i])) {
                    continue;
                }
                int c = 0;
                Iterator ms2 = files[i].getMethods().iterator();
                while (ms2.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms2.next();
                    if (!mi.isConstructor() && !"<clinit>".equals(mi.getName())) {
                        continue;
                    }
                    CodeAttribute ca = mi.getCodeAttribute();
                    if (ca != null) {
                        c += Skin64Surgery.classicSites(ca, files[i].getConstPool(), model).size();
                    }
                }
                if (c > 0) {
                    holders.add(names[i]);
                    total += c;
                }
            }
            if (total < 1 || total > 3) {
                return null;
            }
            return (String[]) holders.toArray(new String[0]);
        } catch (Exception e) {
            return null;
        }
    }

    // Reflection hook: PatchAll looks this up on Skin64Addon; the scanner lives in Skin64Surgery.
    private static ArrayList armWidthSites(ConstPool cp, CodeAttribute ca, String cubeDotted) throws Exception {
        return Skin64Surgery.armWidthSites(cp, ca, cubeDotted);
    }

    /** The constant 2nd float of the model's (F)V: aload_0; fload_1; CONST; invokespecial this(FF)V. */
    private static float delegSecondFloat(MethodInfo deleg) throws Exception {
        ConstPool cp = deleg.getConstPool();
        CodeAttribute ca = deleg.getCodeAttribute();
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        int m = pList.size();
        for (int k = 3; k < m; k++) { // the deleg invokespecial is the 4th instruction
            if (((Integer) oList.get(k)).intValue() != 183) {
                continue;
            }
            int ip = ((Integer) pList.get(k)).intValue();
            int idx = ci.u16bitAt(ip + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !cp.getClassName().equals(cp.getMethodrefClassName(idx))
                || !"<init>".equals(cp.getMethodrefName(idx))
                || !"(FF)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            if (((Integer) oList.get(k - 3)).intValue() != 42) { // aload_0
                return Float.NaN;
            }
            if (((Integer) oList.get(k - 2)).intValue() != 35) { // fload_1
                return Float.NaN;
            }
            int op = ((Integer) oList.get(k - 1)).intValue();
            if (op >= 11 && op <= 13) { // fconst_0/1/2
                return op - 11;
            }
            return Skin64Surgery.ldcFloat(cp, ci, op, ((Integer) pList.get(k - 1)).intValue());
        }
        return Float.NaN;
    }

    private static int countModelCtorSites(ClassFile cf, String modelDotted, String desc) {
        int c = 0;
        ConstPool cp = cf.getConstPool();
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            MethodInfo mi = (MethodInfo) ms.next();
            if (!mi.isConstructor()) {
                continue;
            }
            CodeAttribute ca = mi.getCodeAttribute();
            if (ca == null) {
                continue;
            }
            CodeIterator ci = ca.iterator();
            try {
                while (ci.hasNext()) {
                    int p = ci.next();
                    if (ci.byteAt(p) == 183) {
                        int idx = ci.u16bitAt(p + 1);
                        if (cp.getTag(idx) == ConstPool.CONST_Methodref
                            && modelDotted.equals(cp.getMethodrefClassName(idx))
                            && "<init>".equals(cp.getMethodrefName(idx))
                            && desc.equals(cp.getMethodrefType(idx))) {
                            c++;
                        }
                    }
                }
            } catch (Exception e) {
                return -1;
            }
        }
        return c;
    }

    // Reflection hook: PatchAll looks this up on Skin64Addon; the scanner lives in Skin64Surgery.
    private static ArrayList armRotYLoads(ConstPool cp, CodeAttribute ca, String cubeDotted) throws Exception {
        return Skin64Surgery.armRotYLoads(cp, ca, cubeDotted);
    }

    /** Era C box sites: invokespecial cube.&lt;init&gt;(Lsuper;II)V count in one code attr. */
    static int countBoxInitsC(CodeAttribute ca, ConstPool cp, String cubeDotted, String ctorDesc) {
        int c = 0;
        CodeIterator ci = ca.iterator();
        try {
            while (ci.hasNext()) {
                int p = ci.next();
                if (ci.byteAt(p) == 183) {
                    int idx = ci.u16bitAt(p + 1);
                    if (cp.getTag(idx) == ConstPool.CONST_Methodref
                        && cubeDotted.equals(cp.getMethodrefClassName(idx))
                        && "<init>".equals(cp.getMethodrefName(idx))
                        && ctorDesc.equals(cp.getMethodrefType(idx))) {
                        c++;
                    }
                }
            }
        } catch (Exception e) {
            return -1;
        }
        return c;
    }

    /**
     * Era C cube anchor: the ModelRenderer class - ctor (Lsuper;II)V, a
     * (II)self setTextureOffset returning this, setRotationPoints (FFF)V,
     * render (F)V, >= 2 float fields (textureWidth/Height among them) and a
     * boolean (mirror). Verified unique across every b1.8..rc2 jar.
     */
    private static boolean isModelRenderer(ClassFile cf) {
        boolean ctor = false, off = false, rp = false, render = false;
        int floats = 0, bools = 0;
        Iterator it = cf.getFields().iterator();
        while (it.hasNext()) {
            String d = ((FieldInfo) it.next()).getDescriptor();
            if ("F".equals(d)) {
                floats++;
            } else if ("Z".equals(d)) {
                bools++;
            }
        }
        if (floats < 2 || bools < 1) {
            return false;
        }
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            MethodInfo mi = (MethodInfo) ms.next();
            String d = mi.getDescriptor();
            String self = "L" + cf.getName().replace('.', '/') + ";";
            if (mi.isConstructor() && d.length() > 6 && d.startsWith("(L") && d.endsWith(";II)V")) {
                ctor = true;
            }
            if (("(II)" + self).equals(d)) {
                off = true;
            }
            if ("(FFF)V".equals(d)) {
                rp = true;
            }
            if ("(F)V".equals(d)) {
                render = true;
            }
        }
        return ctor && off && rp && render;
    }

    /**
     * Era B/C texman anchor: the texture manager in the jars where the
     * (String)I body no longer calls ImageIO.read directly - the class carries
     * (String)I + (BufferedImage)I and an ImageIO.read somewhere in its bodies.
     */
    private static boolean isTexmanB(ClassFile cf) {
        boolean sI = false, bI = false, read = false;
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            MethodInfo mi = (MethodInfo) ms.next();
            String d = mi.getDescriptor();
            if ("(Ljava/lang/String;)I".equals(d)) {
                sI = true;
            }
            if ("(Ljava/awt/image/BufferedImage;)I".equals(d)) {
                bI = true;
            }
            if (mi.getCodeAttribute() != null && texmanBodyCallsRead(mi)) {
                read = true;
            }
        }
        return sI && bI && read;
    }

    private static boolean texmanBodyCallsRead(MethodInfo mi) {
        CodeAttribute ca = mi.getCodeAttribute();
        ConstPool cp = mi.getConstPool();
        CodeIterator ci = ca.iterator();
        try {
            while (ci.hasNext()) {
                int p = ci.next();
                if (ci.byteAt(p) == 184) {
                    int idx = ci.u16bitAt(p + 1);
                    if (cp.getTag(idx) == ConstPool.CONST_Methodref
                        && "javax.imageio.ImageIO".equals(cp.getMethodrefClassName(idx))
                        && "read".equals(cp.getMethodrefName(idx))) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    static int countBoxInits(ConstPool cp, CodeAttribute ca, String cubeDotted) {
        int c = 0;
        CodeIterator ci = ca.iterator();
        try {
            while (ci.hasNext()) {
                int p = ci.next();
                if (ci.byteAt(p) == 183) {
                    int idx = ci.u16bitAt(p + 1);
                    if (cp.getTag(idx) == ConstPool.CONST_Methodref
                        && cubeDotted.equals(cp.getMethodrefClassName(idx))
                        && "<init>".equals(cp.getMethodrefName(idx))
                        && "(II)V".equals(cp.getMethodrefType(idx))) {
                        c++;
                    }
                }
            }
        } catch (Exception e) {
            return -1;
        }
        return c;
    }

    /** texman predicate: a (String)I method whose body calls ImageIO.read. */
    private static boolean isTexman(ClassFile cf) {
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            MethodInfo mi = (MethodInfo) ms.next();
            if (!"(Ljava/lang/String;)I".equals(mi.getDescriptor())) {
                continue;
            }
            CodeAttribute ca = mi.getCodeAttribute();
            if (ca == null) {
                continue;
            }
            ConstPool cp = mi.getConstPool();
            CodeIterator ci = ca.iterator();
            try {
                while (ci.hasNext()) {
                    int p = ci.next();
                    if (ci.byteAt(p) == 184) {
                        int idx = ci.u16bitAt(p + 1);
                        if (cp.getTag(idx) == ConstPool.CONST_Methodref
                            && "javax.imageio.ImageIO".equals(cp.getMethodrefClassName(idx))
                            && "read".equals(cp.getMethodrefName(idx))) {
                            return true;
                        }
                    }
                }
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** VERIFIED-row compare: an empty expected cell means "role absent by era" (null). */
    private static boolean eqRow(String want, String got) {
        if (want.isEmpty()) {
            return got == null;
        }
        return want.equals(got);
    }

    /** The indev/infdev skin converter: public (BufferedImage)->BufferedImage
     *  whose body crops the source to 64x32 - constructs a BufferedImage,
     *  drawImages the source into it, AND carries the bipush 64 / bipush 32
     *  crop constants. The constants are what pins the class to the pre-1.8
     *  sheet size: a client that no longer crops (or a lookalike copy helper)
     *  matches 0 times, so the role stays empty instead of neutralizing the
     *  wrong class. */
    private static boolean isSkinConverter(ClassFile cf) {
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            MethodInfo mi = (MethodInfo) ms.next();
            if (!"(Ljava/awt/image/BufferedImage;)Ljava/awt/image/BufferedImage;".equals(mi.getDescriptor())) {
                continue;
            }
            if ((mi.getAccessFlags() & 1) == 0) {
                continue;
            }
            CodeAttribute ca = mi.getCodeAttribute();
            if (ca == null) {
                continue;
            }
            ConstPool cp = mi.getConstPool();
            CodeIterator ci = ca.iterator();
            boolean ctor = false;
            boolean draw = false;
            boolean w64 = false;
            boolean h32 = false;
            try {
                while (ci.hasNext()) {
                    int p = ci.next();
                    int op = ci.byteAt(p);
                    if (op == 16) { // bipush: the crop dimensions
                        int val = ci.signedByteAt(p + 1);
                        if (val == 64) {
                            w64 = true;
                        } else if (val == 32) {
                            h32 = true;
                        }
                    }
                    if (op == 182 || op == 183) {
                        int idx = ci.u16bitAt(p + 1);
                        if (cp.getTag(idx) == ConstPool.CONST_Methodref) {
                            // javassist returns dotted class names here
                            String cls = cp.getMethodrefClassName(idx);
                            String nm = cp.getMethodrefName(idx);
                            if ("java.awt.image.BufferedImage".equals(cls) && "<init>".equals(nm)) {
                                ctor = true;
                            }
                            if ("java.awt.Graphics".equals(cls) && "drawImage".equals(nm)) {
                                draw = true;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                return false;
            }
            if (ctor && draw && w64 && h32) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, byte[]> collectClasses() {
        Map<String, byte[]> out = new HashMap<String, byte[]>();
        String cp = System.getProperty("java.class.path");
        if (cp == null) {
            return out;
        }
        String[] parts = cp.split(java.io.File.pathSeparator);
        for (int p = 0; p < parts.length; p++) {
            java.io.File f = new java.io.File(parts[p]);
            if (!f.isFile() || !f.getName().toLowerCase().endsWith(".jar")) {
                continue;
            }
            JarFile jar = null;
            try {
                jar = new JarFile(f);
                Enumeration<JarEntry> en = jar.entries();
                while (en.hasMoreElements()) {
                    JarEntry e = en.nextElement();
                    String nm = e.getName();
                    if (!nm.endsWith(".class") || nm.indexOf('$') >= 0) {
                        continue;
                    }
                    try {
                        InputStream in = jar.getInputStream(e);
                        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) e.getSize());
                        byte[] buf = new byte[8192];
                        int r;
                        while ((r = in.read(buf)) > 0) {
                            bos.write(buf, 0, r);
                        }
                        in.close();
                        out.put(nm.substring(0, nm.length() - 6).replace('/', '.'), bos.toByteArray());
                    } catch (Throwable t) {
                        // unreadable entry; skip
                    }
                }
            } catch (Throwable t) {
                // not a jar / locked; skip
            } finally {
                if (jar != null) {
                    try {
                        jar.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return out;
    }

    private static boolean hasFloats(ConstPool cp) {
        boolean a = false, b = false, c = false;
        for (int i = 1; i < cp.getSize(); i++) {
            if (cp.getTag(i) == ConstPool.CONST_Float) {
                float v = cp.getFloatInfo(i);
                if (v == FACE_FLOATS[0]) {
                    a = true;
                } else if (v == FACE_FLOATS[1]) {
                    b = true;
                } else if (v == FACE_FLOATS[2]) {
                    c = true;
                }
            }
        }
        return a && b && c;
    }

    private static boolean hasField(ClassFile cf, String descriptor) {
        Iterator it = cf.getFields().iterator();
        while (it.hasNext()) {
            if (descriptor.equals(((FieldInfo) it.next()).getDescriptor())) {
                return true;
            }
        }
        return false;
    }

    private static int countFields(ClassFile cf, String descriptor) {
        int c = 0;
        Iterator it = cf.getFields().iterator();
        while (it.hasNext()) {
            if (descriptor.equals(((FieldInfo) it.next()).getDescriptor())) {
                c++;
            }
        }
        return c;
    }

    private static boolean hasCtor(ClassFile cf, String descriptor) {
        Iterator it = cf.getMethods().iterator();
        while (it.hasNext()) {
            MethodInfo mi = (MethodInfo) it.next();
            if (mi.isConstructor() && descriptor.equals(mi.getDescriptor())) {
                return true;
            }
        }
        return false;
    }

    /** Distinct fields of the model (of cube type) referenced from cf's constant pool. */
    private static int distinctBoxRefs(ClassFile cf, String modelDotted, String cubeDesc) {
        ConstPool cp = cf.getConstPool();
        ArrayList seen = new ArrayList();
        for (int i = 1; i < cp.getSize(); i++) {
            if (cp.getTag(i) == ConstPool.CONST_Fieldref
                && modelDotted.equals(cp.getFieldrefClassName(i))
                && cubeDesc.equals(cp.getFieldrefType(i))) {
                String nm = cp.getFieldrefName(i);
                if (!seen.contains(nm)) {
                    seen.add(nm);
                }
            }
        }
        return seen.size();
    }

    /** The cube's array field type that is not the face array = the vertex type. */
    private static String otherArrayType(ClassFile cf, String faceDesc) {
        Iterator it = cf.getFields().iterator();
        while (it.hasNext()) {
            String d = ((FieldInfo) it.next()).getDescriptor();
            if (d.startsWith("[L") && !d.equals(faceDesc)) {
                return d.substring(2, d.length() - 1).replace('/', '.');
            }
        }
        return null;
    }

    /** Load-time role confirmation; never mutates (skeleton phase). */
    private Transformer confirm(final String className, final String role) {
        return new Transformer() {
            private boolean done = false;

            public byte[] transform(String name, byte[] bytecode) throws Exception {
                if (this.done || name == null || !name.equals(className)) {
                    return null;
                }
                this.done = true;
                Logger.info("[skin64] " + role + " \"" + name + "\" loaded (skeleton, no mutation yet)");
                return null;
            }
        };
    }
}
