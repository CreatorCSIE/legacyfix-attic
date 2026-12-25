package uk.betacraft.legacyfix.addons.skin64;

import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtConstructor;
import javassist.CtField;
import javassist.CtMethod;
import javassist.CtNewMethod;
import javassist.Modifier;
import javassist.bytecode.AccessFlag;
import javassist.bytecode.ClassFile;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ConstPool;
import javassist.bytecode.FieldInfo;
import javassist.bytecode.MethodInfo;
import uk.betacraft.legacyfix.Agent;
import uk.betacraft.legacyfix.Logger;
import uk.betacraft.legacyfix.patch.api.CtTransformer;

import java.util.ArrayList;
import java.util.Iterator;

/**
 * The javassist surgery bodies for the skin64 addon: the five CtTransformers
 * (face/model/texman/render/converter) and their byte-level helpers. Split out
 * of Skin64Addon verbatim - the structural scan, the VERIFIED rows and the
 * transformer registration stay in Skin64Addon (same package). Members are
 * package-private static where Skin64Addon reaches them, private otherwise.
 */
class Skin64Surgery {

    /**
     * face surgery: rewrite the "ldc 32.0f; fdiv" v-divisor sites into
     * "getstatic lf$vDiv; fdiv" (lf$vDiv defaults to 32.0f, so every model
     * outside the fb bracket keeps byte-identical UVs; the face class uses
     * 32.0f only as the v divisor - verified across all pinned jars). The fb
     * ctor brackets box creation with 64.0f/32.0f writes: the upgraded sheets
     * are 64 tall, so the seven player-family boxes must divide v by 64.
     */
    static CtTransformer faceSurgery() {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                // dry scan first: a class that matched the float-triple anchor but
                // carries no 32.0f-fdiv site differs from the expected pipeline -
                // leave it byte-identical (no field, no rewrite) rather than half-patch
                int sites = 0;
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    CodeAttribute ca = ((MethodInfo) ms.next()).getCodeAttribute();
                    if (ca != null) {
                        sites += countVDiv(ca, cp);
                    }
                }
                if (sites == 0) {
                    Logger.error("skin64: face class has no 32.0f-fdiv site - jar differs, leaving it alone.");
                    return;
                }
                cc.addField(CtField.make("public static float lf$vDiv = 32.0f;", cc));
                int fref = cp.addFieldrefInfo(cp.getThisClassInfo(), "lf$vDiv", "F");
                int patched = 0;
                ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    CodeAttribute ca = ((MethodInfo) ms.next()).getCodeAttribute();
                    if (ca != null) {
                        patched += replaceVDiv(ca, cp, fref);
                    }
                }
                Logger.info("[skin64] face: " + patched + " v-divisor site(s) -> lf$vDiv.");
            }
        };
    }

    /** Dry count of the ldc/ldc_w 32.0f + fdiv sites (same scan as replaceVDiv). */
    private static int countVDiv(CodeAttribute ca, ConstPool cp) throws Exception {
        int c = 0;
        CodeIterator ci = ca.iterator();
        int prev = -1;
        while (ci.hasNext()) {
            int p = ci.next();
            int op = ci.byteAt(p);
            if (op == 110 && prev >= 0) { // fdiv right after a 32.0f load
                c++;
            }
            int idx = -1;
            if (op == 18) { // ldc: 2 bytes
                idx = ci.signedByteAt(p + 1) & 0xFF;
            } else if (op == 19) { // ldc_w: 3 bytes
                idx = ci.u16bitAt(p + 1);
            }
            prev = (idx >= 0 && cp.getTag(idx) == ConstPool.CONST_Float && cp.getFloatInfo(idx) == 32.0f) ? 1 : -1;
        }
        return c;
    }

    /** ldc/ldc_w of float 32.0f immediately followed by fdiv -> getstatic lf$vDiv (ldc grows by 1 byte). */
    private static int replaceVDiv(CodeAttribute ca, ConstPool cp, int fref) throws Exception {
        ArrayList sites = new ArrayList(); // {pos, len}
        CodeIterator ci = ca.iterator();
        int prev = -1, prevLen = 0;
        while (ci.hasNext()) {
            int p = ci.next();
            int op = ci.byteAt(p);
            if (op == 110 && prev >= 0) { // fdiv right after a 32.0f load
                sites.add(new int[]{prev, prevLen});
            }
            int idx = -1, len = 0;
            if (op == 18) { // ldc: 2 bytes
                idx = ci.signedByteAt(p + 1) & 0xFF;
                len = 2;
            } else if (op == 19) { // ldc_w: 3 bytes
                idx = ci.u16bitAt(p + 1);
                len = 3;
            }
            if (idx >= 0 && cp.getTag(idx) == ConstPool.CONST_Float && cp.getFloatInfo(idx) == 32.0f) {
                prev = p;
                prevLen = len;
            } else {
                prev = -1;
            }
        }
        CodeIterator ci2 = ca.iterator();
        for (int k = sites.size() - 1; k >= 0; k--) {
            int[] s = (int[]) sites.get(k);
            int p = s[0];
            if (s[1] == 2) {
                ci2.insertGap(p + 2, 1); // ldc(2) -> getstatic(3): grow the slot
            }
            ci2.writeByte(178, p); // getstatic
            ci2.write16bit(fref, p + 1);
        }
        return sites.size();
    }

    /**
     * fb surgery: the two mirror boxes (armL 40,16 / legL 0,16) move to their
     * own UV band - (32,48)/(16,48) - and lose the mirror flag, matching the
     * 1.8 layout the upgraded sheets carry. The ctor is additionally bracketed
     * with lf$vDiv = 64.0f ... 32.0f. Any deviation from the verified shape
     * (7 boxes, exactly 2 mirrors at the classic origins) leaves the class
     * untouched - ec extends fb and adds no boxes, so zombie/skeleton ride
     * along through super(). With the slim route armed (premain anchor check)
     * the surgically-rewritten (FF)V ctor is additionally copied to a public
     * (FFI)V whose two arm boxes take the width from slot 3 (iload_3), so the
     * player render can construct 3px/4px instances without touching the
     * original ctor semantics; the old ctors keep iconst_4 forever. The classic
     * route (slim==2) instead copies the surgical (F)V to a public (FI)V whose
     * arm boxes take the width from slot 2 (iload_2) - classic models have no
     * (FF)V pair, the (F)V IS the full ctor.
     *
     * A-route (64x64 complete): five real 3D layer boxes (body/armR/armL/
     * legR/legL, 1.8 UV bands, grow = base grow + 0.25, base pivots) are
     * appended to the model - fields, lf$initLayers (called inside the
     * vDiv=64 bracket), lf$syncLayers (appended to the rotation driver so the
     * layers swing with their bases) and lf$setLayers (armor hiding hook).
     * The render method gains five base-shaped render lines. All names
     * (cube methods, showModel flag, rotation fields, box fields) are
     * discovered from the bytes; a missing anchor skips only the layers.
     */
    static CtTransformer modelSurgery(final String face, final String cube, final int slim, final boolean alphaTest) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                MethodInfo ctor = null;
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    if (!mi.isConstructor()) {
                        continue;
                    }
                    CodeAttribute ca = mi.getCodeAttribute();
                    if (ca != null) {
                        int bc = Skin64Addon.countBoxInits(cp, ca, cube);
                        // 7 = classic/indev/infdev/early-Alpha biped; 9 = the
                        // Beta biped (same seven boxes plus cloak(0,0)/ears(24,0)
                        // prepended, both riding the vDiv bracket unchanged)
                        if (bc == 7 || bc == 9) {
                            ctor = mi;
                            break;
                        }
                    }
                }
                if (ctor == null) {
                    Logger.error("skin64: no 7-box ctor in " + cc.getName() + " - jar differs, leaving it alone.");
                    return;
                }
                CodeAttribute ca = ctor.getCodeAttribute();
                CodeIterator ci = ca.iterator();
                ArrayList pList = new ArrayList();
                ArrayList oList = new ArrayList();
                while (ci.hasNext()) {
                    int p = ci.next();
                    pList.add(new Integer(p));
                    oList.add(new Integer(ci.byteAt(p)));
                }
                // boxes: {uPos, uVal, vPos, vVal, mirrorPos}; mirrorFields tracks
                // which cube boolean each mirror write targeted (the cube class
                // carries several booleans - only the ctor tells us which is mirror)
                ArrayList boxes = new ArrayList();
                ArrayList mirrorFields = new ArrayList();
                ArrayList boxFields = new ArrayList(); // model field name per box (A-route layers)
                int lastReturn = -1;
                int m = pList.size();
                for (int k = 0; k < m; k++) {
                    int op = ((Integer) oList.get(k)).intValue();
                    int p = ((Integer) pList.get(k)).intValue();
                    if (op == 177) {
                        lastReturn = p;
                    }
                    // getClassInfo may hand back dots in this javassist fork - normalize
                    if (op == 187 && k + 4 < m && cube.equals(cp.getClassInfo(ci.u16bitAt(p + 1)).replace('/', '.'))
                        && ((Integer) oList.get(k + 1)).intValue() == 89
                        && isIntLoad(((Integer) oList.get(k + 2)).intValue())
                        && isIntLoad(((Integer) oList.get(k + 3)).intValue())
                        && ((Integer) oList.get(k + 4)).intValue() == 183) {
                        int ip = ((Integer) pList.get(k + 4)).intValue();
                        int mr = ci.u16bitAt(ip + 1);
                        if (cp.getTag(mr) == ConstPool.CONST_Methodref
                            && cube.equals(cp.getMethodrefClassName(mr))
                            && "<init>".equals(cp.getMethodrefName(mr))
                            && "(II)V".equals(cp.getMethodrefType(mr))) {
                            int uPos = ((Integer) pList.get(k + 2)).intValue();
                            int vPos = ((Integer) pList.get(k + 3)).intValue();
                            boxes.add(new int[]{uPos,
                                intLoadValue(ci, ((Integer) oList.get(k + 2)).intValue(), uPos),
                                vPos,
                                intLoadValue(ci, ((Integer) oList.get(k + 3)).intValue(), vPos), -1});
                            mirrorFields.add(null);
                            // the box's model field: putfield <model>.X:Lcube; right
                            // after the (II)V invokespecial (A-route layer mapping)
                            String bf = null;
                            if (k + 5 < m && ((Integer) oList.get(k + 5)).intValue() == 181) {
                                int fr2 = ci.u16bitAt(((Integer) pList.get(k + 5)).intValue() + 1);
                                if (cp.getTag(fr2) == ConstPool.CONST_Fieldref
                                    && ("L" + cube.replace('.', '/') + ";").equals(cp.getFieldrefType(fr2))
                                    && cc.getName().equals(cp.getFieldrefClassName(fr2).replace('/', '.'))) {
                                    bf = cp.getFieldrefName(fr2);
                                }
                            }
                            boxFields.add(bf);
                        }
                    }
                    if (op == 4 && k + 1 < m && ((Integer) oList.get(k + 1)).intValue() == 181
                        && !boxes.isEmpty()) { // iconst_1; putfield cube.BOOL:Z
                        int pp = ((Integer) pList.get(k + 1)).intValue();
                        int fr = ci.u16bitAt(pp + 1);
                        if (cp.getTag(fr) == ConstPool.CONST_Fieldref
                            && cube.equals(cp.getFieldrefClassName(fr))
                            && "Z".equals(cp.getFieldrefType(fr))) {
                            int[] b = (int[]) boxes.get(boxes.size() - 1);
                            if (b[4] < 0) {
                                b[4] = p;
                                mirrorFields.set(boxes.size() - 1, cp.getFieldrefName(fr));
                            }
                        }
                    }
                }
                if ((boxes.size() != 7 && boxes.size() != 9) || lastReturn < 0) {
                    Logger.error("skin64: " + cc.getName() + " ctor shape changed (" + boxes.size()
                        + " boxes), leaving it alone.");
                    return;
                }
                int arm = -1, leg = -1, mirrors = 0;
                String mirrorName = null;
                for (int b = 0; b < boxes.size(); b++) {
                    int[] box = (int[]) boxes.get(b);
                    if (box[4] < 0) {
                        continue;
                    }
                    mirrors++;
                    String fn = (String) mirrorFields.get(b);
                    if (mirrorName == null) {
                        mirrorName = fn;
                    } else if (!mirrorName.equals(fn)) {
                        mirrorName = null; // two different booleans - not the mirror pair
                        break;
                    }
                    if (box[1] == 40 && box[3] == 16) {
                        arm = b;
                    } else if (box[1] == 0 && box[3] == 16) {
                        leg = b;
                    }
                }
                if (mirrors != 2 || arm < 0 || leg < 0 || mirrorName == null) {
                    Logger.error("skin64: mirror boxes are not the classic arm(40,16)/leg(0,16) pair in "
                        + cc.getName() + ", leaving it alone.");
                    return;
                }
                int[] ab = (int[]) boxes.get(arm);
                int[] lb = (int[]) boxes.get(leg);
                // the origin loads must be bipush (and the leg u may be iconst_0)
                if (ci.byteAt(ab[0]) != 16 || ci.byteAt(ab[2]) != 16 || ci.byteAt(lb[2]) != 16
                    || (ci.byteAt(lb[0]) != 16 && ci.byteAt(lb[0]) != 3)) {
                    Logger.error("skin64: mirror origins are not plain bipush/iconst loads in "
                        + cc.getName() + ", leaving it alone.");
                    return;
                }

                int fvref = cp.addFieldrefInfo(cp.addClassInfo(face.replace('.', '/')), "lf$vDiv", "F");
                int idx64 = cp.addFloatInfo(64.0f);
                int idx32 = cp.addFloatInfo(32.0f);

                // ---- A-route discovery: the five true-3D layer boxes need the
                // cube's method names, its showModel flag, the model's render and
                // rotation-driver methods and the five base box field names. Any
                // miss only skips the layers; the B-route surgery still applies.
                String bodyF = null, armRF = null, armLF = null, legRF = null, legLF = null;
                for (int b = 0; b < boxes.size(); b++) {
                    int[] box = (int[]) boxes.get(b);
                    String fn = (String) boxFields.get(b);
                    if (fn == null) {
                        continue;
                    }
                    if (box[1] == 16 && box[3] == 16) {
                        bodyF = fn;
                    } else if (box[1] == 40 && box[3] == 16) {
                        if (box[4] >= 0) armLF = fn; else armRF = fn;
                    } else if (box[1] == 0 && box[3] == 16) {
                        if (box[4] >= 0) legLF = fn; else legRF = fn;
                    }
                }
                boolean layers = bodyF != null && armRF != null && armLF != null && legRF != null && legLF != null;
                CtClass cubeCt = null;
                String addBox = null, setPivot = null, showModel = null;
                MethodInfo renderMi = null, driverMi = null;
                int renderRet = -1, driverRet = -1, renderMref = -1, pushPos = -1, pushLen = 0;
                ArrayList rotNames = new ArrayList();
                if (layers) {
                    try {
                        cubeCt = cc.getClassPool().get(cube);
                        ClassFile cubeCf = cubeCt.getClassFile();
                        addBox = cubeMethodName(cubeCf, "(FFFIIIF)V");
                        setPivot = cubeMethodName(cubeCf, "(FFF)V");
                        showModel = showModelName(cubeCf);
                        layers = addBox != null && setPivot != null && showModel != null;
                    } catch (Exception e) {
                        layers = false;
                    }
                }
                if (layers) {
                    String cubeInt = cube.replace('.', '/');
                    Iterator ms2 = cf.getMethods().iterator();
                    while (ms2.hasNext()) {
                        MethodInfo mi = (MethodInfo) ms2.next();
                        if (!"(FFFFFF)V".equals(mi.getDescriptor()) || mi.getCodeAttribute() == null) {
                            continue;
                        }
                        CodeAttribute ca2 = mi.getCodeAttribute();
                        CodeIterator ci2 = ca2.iterator();
                        byte[] code = ca2.getCode();
                        ArrayList pL = new ArrayList();
                        ArrayList oL = new ArrayList();
                        try {
                            while (ci2.hasNext()) {
                                int p = ci2.next();
                                pL.add(new Integer(p));
                                oL.add(new Integer(code[p] & 0xFF));
                            }
                        } catch (Exception e) {
                            layers = false;
                            break;
                        }
                        int triples = 0, lastRet = -1, mref = -1, pp = -1, pl = 0;
                        java.util.HashSet rotSet = new java.util.HashSet();
                        try {
                            int mm = pL.size();
                            for (int k = 0; k < mm; k++) {
                                int op = ((Integer) oL.get(k)).intValue();
                                int p = ((Integer) pL.get(k)).intValue();
                                if (op == 177) {
                                    lastRet = p;
                                } else if (op == 182 && k >= 2) {
                                    int idx = ci2.u16bitAt(p + 1);
                                    if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                        && cube.equals(cp.getMethodrefClassName(idx).replace('/', '.'))
                                        && "(F)V".equals(cp.getMethodrefType(idx))) {
                                        int pop = ((Integer) oL.get(k - 1)).intValue();
                                        int gop = ((Integer) oL.get(k - 2)).intValue();
                                        if (gop == 180 && isFloatLoad(pop)) {
                                            int gp = ((Integer) pL.get(k - 2)).intValue();
                                            int fr = ci2.u16bitAt(gp + 1);
                                            if (cp.getTag(fr) == ConstPool.CONST_Fieldref
                                                && cc.getName().equals(cp.getFieldrefClassName(fr).replace('/', '.'))
                                                && ("L" + cubeInt + ";").equals(cp.getFieldrefType(fr))) {
                                                triples++;
                                                if (mref < 0) {
                                                    mref = idx;
                                                    pp = ((Integer) pL.get(k - 1)).intValue();
                                                    pl = floatLoadLen(pop);
                                                }
                                            }
                                        }
                                    }
                                } else if (op == 181) {
                                    int idx = ci2.u16bitAt(p + 1);
                                    if (cp.getTag(idx) == ConstPool.CONST_Fieldref
                                        && cube.equals(cp.getFieldrefClassName(idx).replace('/', '.'))
                                        && "F".equals(cp.getFieldrefType(idx))) {
                                        rotSet.add(cp.getFieldrefName(idx));
                                    }
                                }
                            }
                        } catch (Exception e) {
                            layers = false;
                            break;
                        }
                        if (triples >= 6 && renderMi == null) {
                            renderMi = mi;
                            renderRet = lastRet;
                            renderMref = mref;
                            pushPos = pp;
                            pushLen = pl;
                        } else if (rotSet.size() >= 2 && driverMi == null) {
                            driverMi = mi;
                            driverRet = lastRet;
                            rotNames.addAll(rotSet);
                        }
                    }
                    layers = layers && renderMi != null && driverMi != null
                        && renderRet >= 0 && driverRet >= 0 && rotNames.size() <= 6;
                }
                if (layers) {
                    // the layer sources are compiled by javassist, which refuses
                    // private members: the cube (II)V ctor, addBox/setPivot, the
                    // showModel flag and every rotation field must be public.
                    // Early indev builds keep them private - skip the whole layer
                    // block there (B-route surgery stays).
                    ClassFile cubeCf = cubeCt.getClassFile();
                    Iterator fis = cubeCf.getFields().iterator();
                    while (fis.hasNext()) {
                        FieldInfo fi = (FieldInfo) fis.next();
                        if ((fi.getName().equals(showModel) || rotNames.contains(fi.getName()))
                            && (fi.getAccessFlags() & AccessFlag.PUBLIC) == 0) {
                            layers = false;
                        }
                    }
                    if (layers) {
                        Iterator fms = cubeCf.getMethods().iterator();
                        while (fms.hasNext()) {
                            MethodInfo cmi = (MethodInfo) fms.next();
                            String d = cmi.getDescriptor();
                            boolean touch = (cmi.isConstructor() && "(II)V".equals(d))
                                || addBox.equals(cmi.getName()) || setPivot.equals(cmi.getName());
                            if (touch && (cmi.getAccessFlags() & AccessFlag.PUBLIC) == 0) {
                                layers = false;
                                break;
                            }
                        }
                    }
                }

                // descending by original position so earlier gaps never shift pending targets
                ci.writeByte(3, lb[4]);                       // leg mirror off
                ci.writeByte(48, lb[2] + 1);                  // leg v 16 -> 48
                if (ci.byteAt(lb[0]) == 16) {
                    ci.writeByte(16, lb[0] + 1);              // leg u bipush 0 -> 16
                } else {
                    ci.insertGap(lb[0], 1);                   // iconst_0 -> bipush 16 (+1 byte)
                    ci.writeByte(16, lb[0]);
                    ci.writeByte(16, lb[0] + 1);
                    lastReturn += 1;
                }
                ci.writeByte(3, ab[4]);                       // arm mirror off
                ci.writeByte(48, ab[2] + 1);                  // arm v 16 -> 48
                ci.writeByte(32, ab[0] + 1);                  // arm u 40 -> 32

                // the layer ctor call goes between the boxes and the /32 restore,
                // inside the vDiv=64 bracket: the layer UVs live in rows 32-64
                int ilMref = -1;
                if (layers) {
                    ilMref = cp.addMethodrefInfo(cp.getThisClassInfo(),
                        cp.addNameAndTypeInfo("lf$initLayers", "(FI)V"));
                    ci.insertGap(lastReturn, 6);
                    ci.writeByte(42, lastReturn);             // aload_0
                    ci.writeByte(35, lastReturn + 1);         // fload_1 (grow)
                    ci.writeByte(7, lastReturn + 2);          // iconst_4 (steve width)
                    ci.writeByte(182, lastReturn + 3);
                    ci.write16bit(ilMref, lastReturn + 4);
                }
                ci.insertGap(lastReturn + (layers ? 6 : 0), 6);
                writePutstatic(ci, lastReturn + (layers ? 6 : 0), idx32, fvref); // restore /32 after the boxes
                ci.insertGap(0, 6);
                writePutstatic(ci, 0, idx64, fvref);          // /64 for the seven boxes
                Logger.info("[skin64] model " + cc.getName() + ": left limbs -> (32,48)/(16,48), vDiv bracketed.");

                if (layers) {
                    // five render lines (same shape as the base boxes) appended
                    // to the render method, and the rotation sync call appended
                    // to the driver so the layers swing with their bases
                    String cubeInt = cube.replace('.', '/');
                    int[] lfrefs = new int[]{
                        cp.addFieldrefInfo(cp.getThisClassInfo(), "lf$bodyLayer", "L" + cubeInt + ";"),
                        cp.addFieldrefInfo(cp.getThisClassInfo(), "lf$armRLayer", "L" + cubeInt + ";"),
                        cp.addFieldrefInfo(cp.getThisClassInfo(), "lf$armLLayer", "L" + cubeInt + ";"),
                        cp.addFieldrefInfo(cp.getThisClassInfo(), "lf$legRLayer", "L" + cubeInt + ";"),
                        cp.addFieldrefInfo(cp.getThisClassInfo(), "lf$legLLayer", "L" + cubeInt + ";")};
                    byte[] push = new byte[pushLen];
                    System.arraycopy(renderMi.getCodeAttribute().getCode(), pushPos, push, 0, pushLen);
                    int lineLen = 1 + 3 + pushLen + 3;
                    CodeIterator rci = renderMi.getCodeAttribute().iterator();
                    // GL_ALPHA_TEST bracket around the five layer lines (armed
                    // for every era-A jar with the boxes armed): the classic
                    // pipeline never enables it, so transparent shell pixels
                    // would render black (or, with the band fill, copy the
                    // base). Discarding them gives the true 1.8 look: painted
                    // overlay floats, unpainted stays invisible. Live-verified
                    // on indev 0223 and classic c0.30 - the constant must be
                    // 3008 (0x0BC0); 3024 is GL_DITHER and silently no-ops the
                    // test (the historic "classic paints black" misdiagnosis).
                    int gl11 = cp.addClassInfo("org/lwjgl/opengl/GL11");
                    int en = cp.addMethodrefInfo(gl11, cp.addNameAndTypeInfo("glEnable", "(I)V"));
                    int dis = cp.addMethodrefInfo(gl11, cp.addNameAndTypeInfo("glDisable", "(I)V"));
                    int af = cp.addMethodrefInfo(gl11, cp.addNameAndTypeInfo("glAlphaFunc", "(IF)V"));
                    // the classic renderer keeps GL_ALPHA_TEST enabled globally
                    // (clouds, GUI, water rely on it), so an unconditional
                    // glDisable at the bracket exit would leak over everything
                    // drawn after the entities. Save the state on entry and
                    // restore it exactly on exit.
                    int isEn = cp.addMethodrefInfo(gl11, cp.addNameAndTypeInfo("glIsEnabled", "(I)Z"));
                    int wasRef = cp.addFieldrefInfo(cp.getThisClassInfo(), "lf$alphaWas", "Z");
                    // the game sets the alpha func ref ONCE at startup (c0.30:
                    // GL_GREATER 0.0, indev: GL_GREATER 0.1) and clouds/GUI are
                    // authored against THAT threshold - semi-transparent texels
                    // (0 < a < ref) must keep failing. Hardcoding a restore value
                    // (0.0) made them pass and painted solid white blocks over
                    // the sky, so the ref is saved/restored exactly as well.
                    int gf = cp.addMethodrefInfo(gl11, cp.addNameAndTypeInfo("glGetFloat", "(I)F"));
                    int refRef = cp.addFieldrefInfo(cp.getThisClassInfo(), "lf$alphaRef", "F");
                    int f05 = cp.addFloatInfo(0.5f);
                    boolean shortLdc = f05 < 256;
                    // pre: save ref(9) + save enable(9) + enable(6) + alphafunc(3+ldc+3) + guard(10)
                    int pre = alphaTest ? 9 + 9 + 6 + 3 + (shortLdc ? 2 : 3) + 3 + 10 : 0;
                    rci.insertGap(renderRet, pre + lineLen * 5 + (alphaTest ? 21 : 0));
                    int q = renderRet;
                    if (alphaTest) {
                        rci.writeByte(17, q); rci.write16bit(3010, q + 1);    // sipush GL_ALPHA_TEST_REF
                        rci.writeByte(184, q + 3); rci.write16bit(gf, q + 4); // glGetFloat
                        rci.writeByte(179, q + 6); rci.write16bit(refRef, q + 7); // putstatic lf$alphaRef
                        q += 9;
                        rci.writeByte(17, q); rci.write16bit(3008, q + 1);    // sipush GL_ALPHA_TEST
                        rci.writeByte(184, q + 3); rci.write16bit(isEn, q + 4); // glIsEnabled
                        rci.writeByte(179, q + 6); rci.write16bit(wasRef, q + 7); // putstatic lf$alphaWas
                        q += 9;
                        rci.writeByte(17, q); rci.write16bit(3008, q + 1);   // sipush GL_ALPHA_TEST
                        rci.writeByte(184, q + 3); rci.write16bit(en, q + 4); // glEnable
                        q += 6;
                        rci.writeByte(17, q); rci.write16bit(516, q + 1);    // sipush GL_GREATER
                        if (shortLdc) {
                            rci.writeByte(18, q + 3); rci.writeByte(f05, q + 4);
                            q += 5;
                        } else {
                            rci.writeByte(19, q + 3); rci.write16bit(f05, q + 4);
                            q += 6;
                        }
                        rci.writeByte(184, q); rci.write16bit(af, q + 1);    // glAlphaFunc(GREATER, 0.5f)
                        q += 3;
                        // null-guard: instances built by an ctor that skipped
                        // lf$initLayers would NPE at the shell lines and skip the
                        // bracket's glDisable, leaking the test over the whole
                        // frame (blocks/GUI vanish - observed live on c0.30).
                        rci.writeByte(42, q);                                // aload_0
                        rci.writeByte(180, q + 1);
                        rci.write16bit(lfrefs[0], q + 2);                    // getfield lf$bodyLayer
                        rci.writeByte(199, q + 4);                           // ifnonnull -> lines
                        rci.write16bit(6, q + 5);
                        rci.writeByte(167, q + 7);                           // goto -> post (skip lines)
                        rci.write16bit(3 + lineLen * 5, q + 8);
                        q += 10;
                    }
                    for (int t = 0; t < 5; t++) {
                        rci.writeByte(42, q);
                        rci.writeByte(180, q + 1);
                        rci.write16bit(lfrefs[t], q + 2);
                        for (int j = 0; j < pushLen; j++) {
                            rci.writeByte(push[j] & 0xFF, q + 4 + j);
                        }
                        rci.writeByte(182, q + 4 + pushLen);
                        rci.write16bit(renderMref, q + 5 + pushLen);
                        q += lineLen;
                    }
                    if (alphaTest) {
                        // restore the saved enable state: was-on -> glEnable,
                        // was-off -> glDisable (21 bytes)
                        rci.writeByte(178, q); rci.write16bit(wasRef, q + 1);  // getstatic lf$alphaWas
                        rci.writeByte(153, q + 3); rci.write16bit(12, q + 4);  // ifeq -> disable block
                        rci.writeByte(17, q + 6); rci.write16bit(3008, q + 7); // sipush GL_ALPHA_TEST
                        rci.writeByte(184, q + 9); rci.write16bit(en, q + 10); // glEnable (was on)
                        rci.writeByte(167, q + 12); rci.write16bit(9, q + 13); // goto end
                        rci.writeByte(17, q + 15); rci.write16bit(3008, q + 16); // sipush GL_ALPHA_TEST
                        rci.writeByte(184, q + 18); rci.write16bit(dis, q + 19); // glDisable (was off)
                        q += 21;
                    }
                    Logger.info("[skin64] alpha bracket installed in " + cc.getName()
                        + "." + renderMi.getName() + " at " + renderRet
                        + " (pre=" + pre + ", 5x" + lineLen + ", post=" + (alphaTest ? 21 : 0) + ").");
                    // c0.30-style face classes divide v at DISPLAY-LIST BAKE time
                    // (first render), long after the ctor bracket restored vDiv=32 -
                    // every box would then bake /32 UVs against a 64-tall sheet.
                    // Bracket the whole render method: 64 at entry (covers the
                    // first-frame bakes), 32 at exit (other models bake in their
                    // own methods and must keep /32).
                    CodeIterator vci = renderMi.getCodeAttribute().iterator();
                    int ldc64Len = idx64 < 256 ? 2 : 3;
                    int ldcAfLen = shortLdc ? 2 : 3;
                    int ldc32Len = idx32 < 256 ? 2 : 3;
                    int head = ldc64Len + 3;
                    // tail: restore the saved alpha func ref (see the pre block:
                    // the game's startup threshold is authored into clouds/GUI
                    // alpha) + vDiv restore. The enable state was already
                    // restored by the conditional block right after the shell
                    // lines - touching it again here would re-disable a state
                    // the game itself turned back on.
                    int tail = (alphaTest ? 3 + 3 + 3 : 0) + ldc32Len + 3;
                    vci.insertGap(0, head);
                    int v = 0;
                    if (idx64 < 256) { vci.writeByte(18, v); vci.writeByte(idx64, v + 1); }
                    else { vci.writeByte(19, v); vci.write16bit(idx64, v + 1); }
                    v += ldc64Len;
                    vci.writeByte(179, v); vci.write16bit(fvref, v + 1); // putstatic lf$vDiv=64
                    // the original last return now sits past the alpha bracket and
                    // the head gap; plant the disable + 32.0f restore right before it
                    CodeIterator wci = renderMi.getCodeAttribute().iterator();
                    int retPos = renderRet + head + pre + lineLen * 5 + (alphaTest ? 21 : 0);
                    wci.insertGap(retPos, tail);
                    if (alphaTest) {
                        wci.writeByte(17, retPos); wci.write16bit(516, retPos + 1); // GL_GREATER
                        wci.writeByte(178, retPos + 3); wci.write16bit(refRef, retPos + 4); // getstatic lf$alphaRef
                        wci.writeByte(184, retPos + 6); wci.write16bit(af, retPos + 7); // glAlphaFunc
                        v = retPos + 9;
                    } else {
                        v = retPos;
                    }
                    if (idx32 < 256) { wci.writeByte(18, v); wci.writeByte(idx32, v + 1); }
                    else { wci.writeByte(19, v); wci.write16bit(idx32, v + 1); }
                    v += ldc32Len;
                    wci.writeByte(179, v); wci.write16bit(fvref, v + 1); // putstatic lf$vDiv=32
                    Logger.info("[skin64] render method vDiv 64/32 bracket installed (head="
                        + head + ", tail=" + tail + " @ " + retPos + ").");
                    int syncMref = cp.addMethodrefInfo(cp.getThisClassInfo(),
                        cp.addNameAndTypeInfo("lf$syncLayers", "()V"));
                    CodeIterator dci = driverMi.getCodeAttribute().iterator();
                    dci.insertGap(driverRet, 4);
                    dci.writeByte(42, driverRet);
                    dci.writeByte(182, driverRet + 1);
                    dci.write16bit(syncMref, driverRet + 2);

                    // fields first (the sync/set sources reference them), then
                    // the three methods - all iterations are finished, adding
                    // here cannot CME
                    addLayerField(cc, cubeCt, "lf$bodyLayer");
                    addLayerField(cc, cubeCt, "lf$armRLayer");
                    addLayerField(cc, cubeCt, "lf$armLLayer");
                    addLayerField(cc, cubeCt, "lf$legRLayer");
                    addLayerField(cc, cubeCt, "lf$legLLayer");
                    if (alphaTest) {
                        // bracket entry state of GL_ALPHA_TEST (see the render
                        // method surgery): static, single-threaded GL context
                        cc.addField(CtField.make("public static boolean lf$alphaWas;", cc));
                        // bracket entry state of the alpha func ref (the game's
                        // startup threshold differs per era: 0.0 classic/0.1 indev)
                        cc.addField(CtField.make("public static float lf$alphaRef = 0.1f;", cc));
                    }
                    cc.addMethod(CtNewMethod.make(initLayersSrc(cube, addBox, setPivot, showModel), cc));
                    cc.addMethod(CtNewMethod.make(syncLayersSrc(rotNames, bodyF, armRF, armLF, legRF, legLF), cc));
                    cc.addMethod(CtNewMethod.make(setLayersSrc(showModel), cc));
                    // classic first-person arm: Minecraft.run() renders the leftArm
                    // cube straight through translateTo+glCallList, bypassing the
                    // render method with the shell lines - the FP arm never showed
                    // its 1.8 sleeve. lf$fpArm renders just the armL shell; the
                    // holder-side surgery brackets it with the vDiv 64/32 pair so
                    // both the shell AND the base armL bake /64 UVs here (the base
                    // list may compile first at this very site), and the game's
                    // globally armed GL_ALPHA_TEST discards the transparent cells.
                    String[] bk = fpBakeNames(cubeCt.getClassFile());
                    String bakeSrc = bk != null ? fpArmSrc(cc.getName(), cube, bk[0], bk[1], bk[2], bk[3]) : null;
                    String renderSrc = "public static void lf$fpArm(" + cc.getName() + " m) { if (m.lf$armLLayer == null) return; "
                        + "m.lf$armLLayer." + cp.getMethodrefName(renderMref) + "(0.0625f); }";
                    boolean baked = false;
                    if (bakeSrc != null) {
                        try {
                            cc.addMethod(CtNewMethod.make(bakeSrc, cc));
                            baked = true;
                        } catch (Throwable t) {
                            // GL11 not resolvable in this pool: the pivot-offset
                            // render form is still better than no sleeve at all
                            Logger.error("skin64: fpArm bake form failed, falling back to render().", t);
                        }
                    }
                    if (!baked) {
                        cc.addMethod(CtNewMethod.make(renderSrc, cc));
                    }
                    Logger.info("[skin64] fp-arm: lf$fpArm " + (baked ? "bake-direct (pivot-free)" : "render-fallback") + ".");
                    // slim-route mirror: the holder-side fpHandSurgery brackets
                    // RenderPlayer.drawFirstPersonHand with this armR sleeve call
                    cc.addMethod(CtNewMethod.make(fpHandSrc(cc.getName(), cp.getMethodrefName(renderMref)), cc));
                    Logger.info("[skin64] model " + cc.getName() + ": 5 layer boxes (" + addBox + "/" + setPivot
                        + "/" + showModel + ", rot " + rotNames.size() + ") + render/sync/setLayers wired.");
                } else {
                    Logger.info("[skin64] model " + cc.getName() + ": layer anchors absent, hat stays the only overlay.");
                    // the render-side armor hook stays resolvable
                    cc.addMethod(CtNewMethod.make("public void lf$setLayers(boolean on) { }", cc));
                }

                if (slim != 0) {
                    // slim ctor copy: indev (slim==1) copies the fully-surgicaled
                    // (FF)V ctor to (FFI)V with the arm width in slot 3; classic
                    // (slim==2) copies the fully-surgicaled (F)V ctor to (FI)V
                    // with the width in slot 2 (this=0, grow=1, I=2). Geometry
                    // identical except the arm boxes take the width from the new
                    // slot; the old ctors keep iconst_4 forever.
                    boolean classic = slim == 2;
                    int wload = classic ? 28 : 29; // iload_2 : iload_3
                    MethodInfo nmi = new MethodInfo(cp, "<init>", ctor, null);
                    nmi.setDescriptor(classic ? "(FI)V" : "(FFI)V");
                    nmi.setAccessFlags(AccessFlag.PUBLIC);
                    cf.addMethod(nmi);
                    CodeAttribute nca = nmi.getCodeAttribute();
                    nca.setMaxLocals(classic ? 3 : 4);
                    ArrayList w = armWidthSites(cp, nca, cube);
                    if (w.size() == 2) {
                        CodeIterator nci = nca.iterator();
                        nci.writeByte(wload, ((Integer) w.get(0)).intValue()); // iconst_4 -> iload
                        nci.writeByte(wload, ((Integer) w.get(1)).intValue());
                        // official cct armR is addBox(1-w, -2, -2, w, 12, 4):
                        // steve (w=4) keeps dx=-3 flush with the body, slim
                        // (w=3) gets dx=-2. A constant -2 would sink the steve
                        // arm 1px into the body shell (live: default char.png).
                        int dxp = armRightDxSite(cp, nca, cube);
                        if (dxp >= 0) {
                            int idx1 = findFloat(cp, 1.0f);
                            int op = nca.getCode()[dxp] & 0xFF;
                            int oldLen = op == 18 ? 2 : 3;
                            byte[] ins = new byte[]{19, (byte) (idx1 >> 8), (byte) idx1,
                                (byte) wload, (byte) 134, (byte) 102}; // ldc_w 1.0f; iload; i2f; fsub
                            if (ins.length != oldLen) {
                                nci.insertGap(dxp, ins.length - oldLen);
                            }
                            for (int j = 0; j < ins.length; j++) {
                                nci.writeByte(ins[j] & 0xFF, dxp + j);
                            }
                        } else {
                            Logger.error("skin64: armR dx anchor missing in " + cc.getName()
                                + ", slim arms keep the steve inner edge (1px body gap).");
                        }
                        Logger.info("[skin64] model " + cc.getName() + ": " + (classic ? "(FI)V" : "(FFI)V")
                            + " added, arm width -> slot " + (classic ? 2 : 3) + ", armR dx -> 1-w.");

                        // official slim drops the arm pivot 0.5px (y 2.0 ->
                        // 2.5, "shoulders slightly lower"); best-effort: a
                        // version whose pivots are not the classic +-5/2/0
                        // pair keeps steve shoulder height but still gets
                        // the flush 3px arms
                        ArrayList rots = armRotYLoads(cp, nca, cube);
                        if (rots.size() == 2) {
                            // y = 4.0f - 0.5f * (float) w: steve 2.0, slim 2.5
                            int idx4 = findFloat(cp, 4.0f);
                            int idx05 = findFloat(cp, 0.5f);
                            byte[] ins = new byte[]{19, (byte) (idx4 >> 8), (byte) idx4,
                                19, (byte) (idx05 >> 8), (byte) idx05,
                                (byte) wload, (byte) 134, (byte) 106, (byte) 102}; // ldc_w 4.0f; ldc_w 0.5f; iload; i2f; fmul; fsub
                            CodeIterator rci = nca.iterator();
                            for (int t = rots.size() - 1; t >= 0; t--) {
                                int p = ((Integer) rots.get(t)).intValue();
                                int oldOp = nca.getCode()[p] & 0xFF;
                                int oldLen = oldOp == 13 ? 1 : (oldOp == 18 ? 2 : 3);
                                if (ins.length != oldLen) {
                                    rci.insertGap(p, ins.length - oldLen);
                                }
                                for (int j = 0; j < ins.length; j++) {
                                    rci.writeByte(ins[j] & 0xFF, p + j);
                                }
                            }
                            Logger.info("[skin64] model " + cc.getName() + ": arm pivots y -> 4-0.5w (steve 2.0 / slim 2.5).");
                        } else {
                            Logger.info("[skin64] model " + cc.getName() + ": arm pivot shape " + rots.size()
                                + " != 2, keeping steve shoulder height.");
                        }
                        // the dx/pivot expressions push extra floats
                        nca.setMaxStack(nca.getMaxStack() + 2);
                        if (layers) {
                            // the copied call lf$initLayers(f, 4) becomes
                            // lf$initLayers(f, iload): width from the new slot,
                            // armY and armR dx derive from w inside the method
                            int site = initLayersSite(cp, nca);
                            if (site > 1) {
                                CodeIterator ici = nca.iterator();
                                ici.writeByte(wload, site - 1); // iconst_4 -> iload
                                Logger.info("[skin64] model " + cc.getName()
                                    + ": slim copy layer width -> slot " + (classic ? 2 : 3) + ", armY computed from w.");
                            } else {
                                Logger.error("skin64: initLayers site missing in " + cc.getName()
                                    + " slim copy, slim layers keep 4px arms.");
                            }
                        }
                    } else {
                        // anchors moved after premain said otherwise (should not
                        // happen): the ctor stays 4px, callers degrade to steve
                        Logger.error("skin64: slim arm anchors moved in " + cc.getName()
                            + " (" + w.size() + " found), the slim ctor copy keeps 4px width.");
                    }
                }
            }
        };
    }

    private static int iv(ArrayList ops, int k) {
        return ((Integer) ops.get(k)).intValue();
    }

    /**
     * Era B biped gate: a ctor with 7 (classic) or 9 (Beta, +cloak/ears) cube
     * boxes where exactly two are mirror=true, one at (40,16) and one at (0,16).
     * This is the same shape modelSurgery verifies before writing; used at
     * premain to pick the player model among the 7/9-field candidates without
     * trusting external rotation drivers (Alpha/Beta drive rotations inside the
     * model class itself).
     */
    static boolean eraBBiped(ClassFile cf, String cube) {
        try {
            ConstPool cp = cf.getConstPool();
            Iterator ms = cf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!mi.isConstructor() || mi.getCodeAttribute() == null) {
                    continue;
                }
                CodeAttribute ca = mi.getCodeAttribute();
                if (Skin64Addon.countBoxInits(cp, ca, cube) != 7
                    && Skin64Addon.countBoxInits(cp, ca, cube) != 9) {
                    continue;
                }
                CodeIterator ci = ca.iterator();
                ArrayList pos = new ArrayList();
                ArrayList ops = new ArrayList();
                while (ci.hasNext()) {
                    int p = ci.next();
                    pos.add(new Integer(p));
                    ops.add(new Integer(ci.byteAt(p)));
                }
                int m = pos.size();
                int lastU = -1, lastV = -1, mirrors = 0, arm = 0, leg = 0;
                for (int k = 0; k < m; k++) {
                    int op = iv(ops, k);
                    int p = ((Integer) pos.get(k)).intValue();
                    if (op == 187 && k + 4 < m
                        && cube.equals(cp.getClassInfo(ci.u16bitAt(p + 1)).replace('/', '.'))
                        && iv(ops, k + 1) == 89 && isIntLoad(iv(ops, k + 2)) && isIntLoad(iv(ops, k + 3))
                        && iv(ops, k + 4) == 183) {
                        int mr = ci.u16bitAt(((Integer) pos.get(k + 4)).intValue() + 1);
                        if (cp.getTag(mr) == ConstPool.CONST_Methodref && cube.equals(cp.getMethodrefClassName(mr))
                            && "<init>".equals(cp.getMethodrefName(mr)) && "(II)V".equals(cp.getMethodrefType(mr))) {
                            lastU = intLoadValue(ci, iv(ops, k + 2), ((Integer) pos.get(k + 2)).intValue());
                            lastV = intLoadValue(ci, iv(ops, k + 3), ((Integer) pos.get(k + 3)).intValue());
                        }
                    }
                    if (op == 4 && k + 1 < m && iv(ops, k + 1) == 181) {
                        int fr = ci.u16bitAt(((Integer) pos.get(k + 1)).intValue() + 1);
                        if (cp.getTag(fr) == ConstPool.CONST_Fieldref && cube.equals(cp.getFieldrefClassName(fr))
                            && "Z".equals(cp.getFieldrefType(fr))) {
                            mirrors++;
                            if (lastU == 40 && lastV == 16) {
                                arm++;
                            } else if (lastU == 0 && lastV == 16) {
                                leg++;
                            }
                        }
                    }
                }
                if (mirrors == 2 && arm == 1 && leg == 1) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Era C (b1.8 .. 1.0.0-rc2) biped surgery. The ModelRenderer pipeline has no
     * shared face divisor: every box carries its own textureWidth/textureHeight
     * floats (ctor default 64/32), and the player model builds nine boxes in its
     * (FF)V ctor as new X(this,u,v) + putfield. The left arm/leg are the two
     * mirror=true boxes at (40,16)/(0,16) - same classic layout as Era A/B.
     *
     * Patch: move armL -> (32,48), legL -> (16,48), clear both mirror flags, and
     * after every putfield except the first (cloak, whose cape band stays 64x32
     * in every era) set that renderer's textureHeight to 64.0f so the upgraded
     * sheet's rows are divided by 64. No slim, no A-route layers: skeleton only.
     *
     * Returns the nine ctor sites {uPos,u,vPos,v,putPos,mirrorPos} or null when
     * the class deviates from the verified shape (caller must leave it alone).
     */
    static int[][] eraCSites(ClassFile cf, String cube) {
        return eraCSites(cf, cube, 9, null);
    }

    /**
     * expectedCount = 9 for the ModelRenderer biped itself (cloak/ears first,
     * 9 boxes) or 4 for a limb-rebuild subclass ctor (skeleton-style: four
     * arm/leg boxes, two of them mirror at the classic origins). baseName =
     * the ModelBase role when the scanned class is NOT its direct child (the
     * cube ctor's receiver is always the base, while cf.getSuperclass() of a
     * grandchild names the intermediate class); null keeps the old behavior.
     */
    static int[][] eraCSites(ClassFile cf, String cube, int expectedCount, String baseName) {
        try {
            ConstPool cp = cf.getConstPool();
            String cubeInt = cube.replace('.', '/');
            String modelInt = baseName != null ? baseName.replace('.', '/') : cf.getSuperclass();
            String ctorDesc = "(L" + modelInt + ";II)V";
            Iterator ms = cf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!mi.isConstructor() || mi.getCodeAttribute() == null) {
                    continue;
                }
                CodeAttribute ca = mi.getCodeAttribute();
                CodeIterator ci = ca.iterator();
                ArrayList pos = new ArrayList();
                ArrayList ops = new ArrayList();
                while (ci.hasNext()) {
                    int p = ci.next();
                    pos.add(new Integer(p));
                    ops.add(new Integer(ci.byteAt(p)));
                }
                int m = pos.size();
                ArrayList sites = new ArrayList();
                for (int k = 0; k < m; k++) {
                    int op = ((Integer) ops.get(k)).intValue();
                    int p = ((Integer) pos.get(k)).intValue();
                    // new X; dup; aload_0; u; v; invokespecial X.<init>(Lsuper;II)V; putfield
                    if (op == 187 && k + 6 < m
                        && cubeInt.equals(cp.getClassInfo(ci.u16bitAt(p + 1)).replace('/', '.'))
                        && iv(ops, k + 1) == 89 && iv(ops, k + 2) == 42
                        && isIntLoad(iv(ops, k + 3)) && isIntLoad(iv(ops, k + 4))
                        && iv(ops, k + 5) == 183 && iv(ops, k + 6) == 181) {
                        int mr = ci.u16bitAt(((Integer) pos.get(k + 5)).intValue() + 1);
                        if (cp.getTag(mr) == ConstPool.CONST_Methodref
                            && cube.equals(cp.getMethodrefClassName(mr))
                            && "<init>".equals(cp.getMethodrefName(mr))
                            && ctorDesc.equals(cp.getMethodrefType(mr))) {
                            int fr = ci.u16bitAt(((Integer) pos.get(k + 6)).intValue() + 1);
                            if (cp.getTag(fr) == ConstPool.CONST_Fieldref
                                && ("L" + cubeInt + ";").equals(cp.getFieldrefType(fr))
                                && cf.getName().equals(cp.getFieldrefClassName(fr).replace('/', '.'))) {
                                int up = ((Integer) pos.get(k + 3)).intValue();
                                int vp = ((Integer) pos.get(k + 4)).intValue();
                                sites.add(new int[]{up, intLoadValue(ci, iv(ops, k + 3), up),
                                    vp, intLoadValue(ci, iv(ops, k + 4), vp),
                                    ((Integer) pos.get(k + 6)).intValue(), -1});
                            }
                        }
                    }
                    // getfield model.F:Lcube; iconst_1 putfield cube.BOOL:Z -> mirror on F
                    if (op == 4 && k >= 1 && k + 1 < m && iv(ops, k + 1) == 181 && iv(ops, k - 1) == 180) {
                        int fr = ci.u16bitAt(((Integer) pos.get(k + 1)).intValue() + 1);
                        if (cp.getTag(fr) == ConstPool.CONST_Fieldref && cube.equals(cp.getFieldrefClassName(fr))
                            && "Z".equals(cp.getFieldrefType(fr))) {
                            int gr = ci.u16bitAt(((Integer) pos.get(k - 1)).intValue() + 1);
                            if (cp.getTag(gr) == ConstPool.CONST_Fieldref
                                && ("L" + cubeInt + ";").equals(cp.getFieldrefType(gr))
                                && cf.getName().equals(cp.getFieldrefClassName(gr).replace('/', '.'))) {
                                String gfn = cp.getFieldrefName(gr);
                                for (int q = 0; q < sites.size(); q++) {
                                    int[] s = (int[]) sites.get(q);
                                    int sfr = ci.u16bitAt(s[4] + 1);
                                    if (gfn.equals(cp.getFieldrefName(sfr)) && s[5] < 0) {
                                        s[5] = p;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
                if (sites.size() != expectedCount) {
                    continue;
                }
                int[][] out = (int[][]) sites.toArray(new int[0][]);
                // shape gate: cloak first at (0,0); exactly two mirrors, one on a
                // (40,16) box and one on a (0,16) box; origins plain loads
                if (expectedCount == 9 && (out[0][1] != 0 || out[0][3] != 0)) {
                    return null;
                }
                int arm = -1, leg = -1, mirrors = 0;
                for (int i = 1; i < out.length; i++) {
                    if (out[i][5] < 0) {
                        continue;
                    }
                    mirrors++;
                    if (out[i][1] == 40 && out[i][3] == 16) {
                        arm = i;
                    } else if (out[i][1] == 0 && out[i][3] == 16) {
                        leg = i;
                    }
                }
                if (mirrors != 2 || arm < 0 || leg < 0) {
                    return null;
                }
                if (ci.byteAt(out[arm][0]) != 16 || ci.byteAt(out[arm][2]) != 16
                    || ci.byteAt(out[leg][2]) != 16
                    || (ci.byteAt(out[leg][0]) != 16 && ci.byteAt(out[leg][0]) != 3)) {
                    return null;
                }
                return out;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The textureHeight float field. The (Lsuper;II)V ctor delegates the pair
     * to setTextureOffset - method (II)Lcube; - which carries
     * `iload_1; i2f; putfield textureWidth; iload_2; i2f; putfield textureHeight`
     * (slots: this=0, u=1, v=2). The v-side field is textureHeight.
     */
    private static String cubeTexHeight(ClassFile cubeCf, String cube) {
        try {
            ConstPool cp = cubeCf.getConstPool();
            String selfDesc = "(II)L" + cube.replace('.', '/') + ";";
            Iterator ms = cubeCf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!selfDesc.equals(mi.getDescriptor()) || mi.getCodeAttribute() == null) {
                    continue;
                }
                CodeAttribute ca = mi.getCodeAttribute();
                CodeIterator ci = ca.iterator();
                ArrayList pos = new ArrayList();
                ArrayList ops = new ArrayList();
                while (ci.hasNext()) {
                    int p = ci.next();
                    pos.add(new Integer(p));
                    ops.add(new Integer(ci.byteAt(p)));
                }
                int m = pos.size();
                String w = null, h = null;
                for (int k = 2; k < m; k++) {
                    if (iv(ops, k) == 181 && iv(ops, k - 1) == 134) { // i2f; putfield
                        int fr = ci.u16bitAt(((Integer) pos.get(k)).intValue() + 1);
                        if (cp.getTag(fr) == ConstPool.CONST_Fieldref && "F".equals(cp.getFieldrefType(fr))
                            && cube.equals(cp.getFieldrefClassName(fr))) {
                            int lo = iv(ops, k - 2);
                            int slot = -1;
                            if (lo >= 26 && lo <= 29) {
                                slot = lo - 26;
                            } else if (lo == 21) {
                                slot = ci.u16bitAt(((Integer) pos.get(k - 2)).intValue() + 1);
                            }
                            if (slot == 1) {
                                w = cp.getFieldrefName(fr);
                            } else if (slot == 2) {
                                h = cp.getFieldrefName(fr);
                            }
                        }
                    }
                }
                if (w != null && h != null && !w.equals(h)) {
                    return h;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Era C arm addBox sites (cube.a(FFFIIIF)V, grow fload_1 last): the two
     * boxes with dy=dz=-2.0f and dims 4/12/4. Returns {widthPos, depthPos}
     * pairs - era C slim arms narrow BOTH width and depth (real 1.8 slim
     * sheets carry 3x3 arm bands, and the front-face UV origin moves with
     * the depth, unlike the era A/B sheets). Legs share the dims but use
     * dy=0, body/head differ, so exactly the two arms match.
     */
    static ArrayList eraCArmSites(ConstPool cp, CodeAttribute ca, String cubeDotted) throws Exception {
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        ArrayList out = new ArrayList();
        int m = pList.size();
        for (int k = 7; k < m; k++) {
            if (((Integer) oList.get(k)).intValue() != 182) { // invokevirtual
                continue;
            }
            int idx = ci.u16bitAt(((Integer) pList.get(k)).intValue() + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !cubeDotted.equals(cp.getMethodrefClassName(idx))
                || !"(FFFIIIF)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            if (((Integer) oList.get(k - 1)).intValue() != 35) { // fload_1 grow
                continue;
            }
            if (((Integer) oList.get(k - 2)).intValue() != 7) { // iconst_4 depth
                continue;
            }
            if (((Integer) oList.get(k - 3)).intValue() != 16) { // bipush
                continue;
            }
            if (ci.signedByteAt(((Integer) pList.get(k - 3)).intValue() + 1) != 12) { // height 12
                continue;
            }
            if (((Integer) oList.get(k - 4)).intValue() != 7) { // iconst_4 width
                continue;
            }
            float dz = ldcFloat(cp, ci, ((Integer) oList.get(k - 5)).intValue(),
                ((Integer) pList.get(k - 5)).intValue());
            float dy = ldcFloat(cp, ci, ((Integer) oList.get(k - 6)).intValue(),
                ((Integer) pList.get(k - 6)).intValue());
            float dx = ldcFloat(cp, ci, ((Integer) oList.get(k - 7)).intValue(),
                ((Integer) pList.get(k - 7)).intValue());
            if (dy == -2.0f && dz == -2.0f && (dx == -3.0f || dx == -1.0f || dx == -2.0f)) {
                out.add(new int[]{((Integer) pList.get(k - 4)).intValue(),
                    ((Integer) pList.get(k - 2)).intValue()});
            }
        }
        return out;
    }

    /**
     * Era C slim ctor copies: (FF)V -> (FFI)V with the arm width taken from
     * slot 3 (depth stays 4 - real 1.8 slim arms are 3x12x4), the rightArm dx
     * rewritten to 1-w and the shoulder pivot y to 4-0.5w (the era A copy
     * surgery semantics), and (F)V -> (FI)V delegating with the width in slot 2.
     * The originals keep iconst_4, so armor models (grow 0.5/1.0) and mob
     * subclasses (ModelSkeleton calls super(0.0F) through the untouched (F)V)
     * stay steve. The renderer ctor sites pick the (FI)V copy per-instance.
     */
    private static void modelCCtorCopies(ClassFile cf, ConstPool cp, MethodInfo ctor,
            String cube, String simpleName) throws Exception {
        MethodInfo nmi = new MethodInfo(cp, "<init>", ctor, null);
        nmi.setDescriptor("(FFI)V");
        nmi.setAccessFlags(AccessFlag.PUBLIC);
        cf.addMethod(nmi);
        CodeAttribute nca = nmi.getCodeAttribute();
        CodeIterator nci = nca.iterator();
        ArrayList wd = eraCArmSites(cp, nca, cube);
        if (wd.size() != 2) {
            Logger.error("skin64: modelC " + simpleName + ": arm w/d sites " + wd.size()
                + " != 2, no slim ctor copies.");
            cf.getMethods().remove(nmi);
            return;
        }
        for (int t = 0; t < 2; t++) {
            int[] pr = (int[]) wd.get(t);
            nci.writeByte(29, pr[0]); // width iconst_4 -> iload_3
            // depth STAYS 4: real 1.8 slim arms are 3x12x4, not 3x12x3
        }
        // the copied ctor carries the layer init call too: the shells must take
        // their width from the slim slot (iconst_4 sits right before the 182)
        int ilSite = initLayersSite(cp, nca);
        if (ilSite > 0) {
            nci.writeByte(29, ilSite - 1);
        }
        // real 1.8 slim semantics (the era A copy surgery, ported): rightArm
        // dx = 1 - w (flush against the body, steve keeps -3, slim gets -2)
        int dxp = armRightDxSite(cp, nca, cube);
        if (dxp >= 0) {
            int idx1 = findFloat(cp, 1.0f);
            int op = nca.getCode()[dxp] & 0xFF;
            int oldLen = op == 18 ? 2 : 3;
            byte[] ins = new byte[]{19, (byte) (idx1 >> 8), (byte) idx1,
                29, (byte) 134, (byte) 102}; // ldc_w 1.0f; iload_3; i2f; fsub
            if (ins.length != oldLen) {
                nci.insertGap(dxp, ins.length - oldLen);
            }
            for (int j = 0; j < ins.length; j++) {
                nci.writeByte(ins[j] & 0xFF, dxp + j);
            }
        } else {
            Logger.error("skin64: modelC " + simpleName + ": armR dx anchor missing, slim arms keep the steve inner edge.");
        }
        // shoulder pivot y = 4 - 0.5w (steve 2.0, slim 2.5 - "shoulders
        // slightly lower"); b1.8 loads it as fconst_2 + fload_2 (the ctor's
        // offsetY), the scan returns the 2.0f base position
        ArrayList rots = armRotYLoads(cp, nca, cube);
        if (rots.size() == 2) {
            int idx4 = findFloat(cp, 4.0f);
            int idx05 = findFloat(cp, 0.5f);
            byte[] ins = new byte[]{19, (byte) (idx4 >> 8), (byte) idx4,
                19, (byte) (idx05 >> 8), (byte) idx05,
                29, (byte) 134, (byte) 106, (byte) 102}; // 4.0f; 0.5f; iload_3; i2f; fmul; fsub
            CodeIterator rci = nca.iterator();
            for (int t = rots.size() - 1; t >= 0; t--) {
                int p = ((Integer) rots.get(t)).intValue();
                int oldOp = nca.getCode()[p] & 0xFF;
                int oldLen = oldOp == 13 ? 1 : (oldOp == 18 ? 2 : 3);
                if (ins.length != oldLen) {
                    rci.insertGap(p, ins.length - oldLen);
                }
                for (int j = 0; j < ins.length; j++) {
                    rci.writeByte(ins[j] & 0xFF, p + j);
                }
            }
            Logger.info("[skin64] modelC " + simpleName + ": slim armR dx -> 1-w, arm pivot y -> 4-0.5w, depth stays 4.");
        } else {
            Logger.error("skin64: modelC " + simpleName + ": arm pivot y sites " + rots.size()
                + " != 2, slim shoulders stay at the steve height.");
        }
        nca.setMaxLocals(4);
        // (FI)V: aload_0; fload_1; fconst_0; iload_2; invokespecial (FFI)V; RETURN
        int nref = cp.addMethodrefInfo(cp.getThisClassInfo(),
            cp.addNameAndTypeInfo("<init>", "(FFI)V"));
        MethodInfo nmi2 = new MethodInfo(cp, "<init>", "(FI)V");
        nmi2.setAccessFlags(AccessFlag.PUBLIC);
        cf.addMethod(nmi2);
        javassist.bytecode.Bytecode bb = new javassist.bytecode.Bytecode(cp, 3, 3);
        bb.addOpcode(42);
        bb.addOpcode(35);
        bb.addOpcode(11);
        bb.addOpcode(28);
        bb.addOpcode(183);
        bb.add(nref >> 8);
        bb.add(nref & 0xFF); // add(183, idx) emits a 1-byte operand in this fork - verify dies
        bb.addOpcode(177);
        nmi2.setCodeAttribute(bb.toCodeAttribute());
        Logger.info("[skin64] modelC " + simpleName
            + ": (FFI)V+(FI)V slim ctors, arm w -> slot 3 (3x12x4 bands).");
    }

    /**
     * Era C slim renderer anchor: the RenderPlayer ctor builds the player
     * model as `new <biped>; dup; fconst_0; invokespecial <init>(F)V` and
     * aliases it through `getfield mainModel:L<base>; checkcast <biped>
     * putfield <bipedField>:L<biped>;`. Both shapes present -> the route can
     * arm (grow!=0 ctor sites stay steve, the alias pair names feed the
     * refresh). Anything else -> era C keeps steve geometry.
     */
    static boolean eraCRendererPlan(ClassFile cf, ClassFile baseCf, String model, String base) {
        try {
            ConstPool cp = cf.getConstPool();
            String baseInt = base.replace('.', '/');
            String modelInt = model.replace('.', '/');
            Iterator ms = cf.getMethods().iterator();
            boolean hasGrow0 = false, hasAlias = false;
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                CodeAttribute ca = mi.getCodeAttribute();
                if (ca == null) {
                    continue;
                }
                CodeIterator ci = ca.iterator();
                ArrayList pList = new ArrayList();
                ArrayList oList = new ArrayList();
                while (ci.hasNext()) {
                    int p = ci.next();
                    pList.add(new Integer(p));
                    oList.add(new Integer(ci.byteAt(p)));
                }
                int m = pList.size();
                for (int k = 0; k < m; k++) {
                    int op = ((Integer) oList.get(k)).intValue();
                    int p = ((Integer) pList.get(k)).intValue();
                    if (op == 187 && k + 3 < m && ((Integer) oList.get(k + 1)).intValue() == 89
                        && ((Integer) oList.get(k + 2)).intValue() == 11
                        && ((Integer) oList.get(k + 3)).intValue() == 183
                        && model.equals(cp.getClassInfo(ci.u16bitAt(p + 1)).replace('/', '.'))) {
                        int mr = ci.u16bitAt(((Integer) pList.get(k + 3)).intValue() + 1);
                        if (cp.getTag(mr) == ConstPool.CONST_Methodref
                            && model.equals(cp.getMethodrefClassName(mr))
                            && "<init>".equals(cp.getMethodrefName(mr))
                            && "(F)V".equals(cp.getMethodrefType(mr))) {
                            hasGrow0 = true;
                        }
                    }
                    if (op == 180 && k + 2 < m
                        && ((Integer) oList.get(k + 1)).intValue() == 192
                        && ((Integer) oList.get(k + 2)).intValue() == 181) {
                        int fr = ci.u16bitAt(p + 1);
                        int ccIdx = ci.u16bitAt(((Integer) pList.get(k + 1)).intValue() + 1);
                        int pf = ci.u16bitAt(((Integer) pList.get(k + 2)).intValue() + 1);
                        if (cp.getTag(fr) == ConstPool.CONST_Fieldref
                            && ("L" + baseInt + ";").equals(cp.getFieldrefType(fr))
                            && model.equals(cp.getClassInfo(ccIdx).replace('/', '.'))
                            && cp.getTag(pf) == ConstPool.CONST_Fieldref
                            && ("L" + modelInt + ";").equals(cp.getFieldrefType(pf))) {
                            hasAlias = true;
                        }
                    }
                }
            }
            return hasGrow0 && hasAlias && baseCf != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Era C slim renderer surgery: every grow-0 `new <biped>(0.0f)` ctor site
     * gains `getstatic SkinUtils.lf$slimW` and switches to the (FI)V copy, so
     * the player model takes the decided width at construction; armor models
     * (grow 0.5/1.0) keep the untouched 4px ctors. lf$refresh rebuilds the
     * mainModel field AND its biped alias when metadata lands late (same
     * Class.forName string discipline as the era B installRefresh - the
     * obfuscated "uk" top-level collision).
     */
    static CtTransformer renderCSlimSurgery(final String model, final String base) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                String baseInt = base.replace('.', '/');
                String modelInt = model.replace('.', '/');
                int suRef = cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils");
                int wref = cp.addFieldrefInfo(suRef, "lf$slimW", "I");
                int fref = cp.addMethodrefInfo(cp.addClassInfo(modelInt),
                    cp.addNameAndTypeInfo("<init>", "(FI)V"));
                String mainName = null, bipedName = null;
                int patched = 0;
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    CodeAttribute ca = mi.getCodeAttribute();
                    if (ca == null) {
                        continue;
                    }
                    CodeIterator ci = ca.iterator();
                    ArrayList pList = new ArrayList();
                    ArrayList oList = new ArrayList();
                    while (ci.hasNext()) {
                        int p = ci.next();
                        pList.add(new Integer(p));
                        oList.add(new Integer(ci.byteAt(p)));
                    }
                    int m = pList.size();
                    ArrayList hits = new ArrayList();
                    for (int k = 0; k < m; k++) {
                        int op = ((Integer) oList.get(k)).intValue();
                        int p = ((Integer) pList.get(k)).intValue();
                        if (op == 187 && k + 3 < m && ((Integer) oList.get(k + 1)).intValue() == 89
                            && ((Integer) oList.get(k + 2)).intValue() == 11
                            && ((Integer) oList.get(k + 3)).intValue() == 183
                            && model.equals(cp.getClassInfo(ci.u16bitAt(p + 1)).replace('/', '.'))) {
                            int mr = ci.u16bitAt(((Integer) pList.get(k + 3)).intValue() + 1);
                            if (cp.getTag(mr) == ConstPool.CONST_Methodref
                                && model.equals(cp.getMethodrefClassName(mr))
                                && "<init>".equals(cp.getMethodrefName(mr))
                                && "(F)V".equals(cp.getMethodrefType(mr))) {
                                hits.add(new Integer(((Integer) pList.get(k + 3)).intValue()));
                            }
                        }
                        if (op == 180 && k + 2 < m && mainName == null
                            && ((Integer) oList.get(k + 1)).intValue() == 192
                            && ((Integer) oList.get(k + 2)).intValue() == 181) {
                            int fr = ci.u16bitAt(p + 1);
                            int ccIdx = ci.u16bitAt(((Integer) pList.get(k + 1)).intValue() + 1);
                            int pf = ci.u16bitAt(((Integer) pList.get(k + 2)).intValue() + 1);
                            if (cp.getTag(fr) == ConstPool.CONST_Fieldref
                                && ("L" + baseInt + ";").equals(cp.getFieldrefType(fr))
                                && model.equals(cp.getClassInfo(ccIdx).replace('/', '.'))
                                && cp.getTag(pf) == ConstPool.CONST_Fieldref
                                && ("L" + modelInt + ";").equals(cp.getFieldrefType(pf))) {
                                mainName = cp.getFieldrefName(fr);
                                bipedName = cp.getFieldrefName(pf);
                            }
                        }
                    }
                    if (hits.isEmpty()) {
                        continue;
                    }
                    for (int t = hits.size() - 1; t >= 0; t--) {
                        int p = ((Integer) hits.get(t)).intValue();
                        ci.insertGap(p, 3);
                        ci.writeByte(178, p);            // getstatic lf$slimW
                        ci.write16bit(wref, p + 1);
                        ci.write16bit(fref, p + 4);      // invokespecial -> (FI)V
                        patched++;
                    }
                    ca.setMaxStack(ca.getMaxStack() + 1);
                }
                if (patched == 0 || mainName == null) {
                    Logger.error("skin64: renderC slim sites vanished in " + cc.getName()
                        + " (" + patched + " sites, alias " + mainName + "), leaving it alone.");
                    return;
                }
                // late-metadata rebuild: swap mainModel (declared in the
                // renderer's superclass) AND the local biped alias
                CtField lw = new CtField(CtClass.intType, "lf$lastW", cc);
                lw.setModifiers(Modifier.STATIC);
                cc.addField(lw);
                CtField rd = new CtField(cc.getClassPool().get("java.lang.Object"), "lf$render", cc);
                rd.setModifiers(Modifier.STATIC);
                cc.addField(rd);
                String cn = cc.getName();
                StringBuffer b = new StringBuffer();
                b.append("public static void lf$refresh() { Object ro = lf$render; if (ro == null) return; ")
                    .append("int w; try { w = Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$slimW\").getInt(null); } catch (Exception ex) { return; } if (w == lf$lastW) return; ")
                    .append("Object m0; try { java.lang.reflect.Constructor mc = Class.forName(\"").append(model)
                    .append("\").getConstructor(new Class[]{Float.TYPE, Integer.TYPE}); ")
                    .append("m0 = mc.newInstance(new Object[]{new Float(0.0f), new Integer(w)}); } catch (Exception e0) { return; }")
                    .append("try { java.lang.reflect.Field df = ro.getClass().getSuperclass().getDeclaredField(\"").append(mainName)
                    .append("\"); df.setAccessible(true); df.set(ro, m0); ")
                    .append("java.lang.reflect.Field mf = ro.getClass().getDeclaredField(\"").append(bipedName)
                    .append("\"); mf.setAccessible(true); mf.set(ro, m0); } catch (Exception e1) { return; }")
                    .append("System.err.println(\"[skin64] renderC refresh rebuilt w=\" + w); lf$lastW = w; }");
                cc.addMethod(CtNewMethod.make(b.toString(), cc));
                CtConstructor[] cs = cc.getConstructors();
                for (int k = 0; k < cs.length; k++) {
                    cs[k].insertAfter("lf$render = this; try { lf$lastW = Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$slimW\").getInt(null); } catch (Exception ex) { }");
                }
                cc.makeClassInitializer().insertAfter(
                    "try { Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$renderClass\").set(null, " + cn + ".class); } catch (Exception ex) { }");
                Logger.info("[skin64] renderC " + cn + ": " + patched
                    + " grow-0 model site(s) -> (FI)V, refresh installed (" + mainName + "/" + bipedName + ").");
            }
        };
    }

    /**
     * Era C layer init: same bands the era A table uses (live-verified against
     * real 1.8 sheets: body 16,32 / armR 40,32 / legR 0,32 / legL 0,48 /
     * armL 48,48), but the ModelRenderer ctor takes the owning model as the
     * first arg and the depth is 4 like the base boxes. grow = base + 0.25,
     * arm width rides the ctor's slim slot.
     */
    private static String initLayersCSrc(String cube, String addBox, String setPivot, String showModel,
            String texH, String boxList) {
        StringBuffer b = new StringBuffer();
        b.append("public void lf$initLayers(float g, int w) { float gr = g + 0.25f; float ay = 4.0f - 0.5f * w; ");
        cLayerBox(b, cube, addBox, setPivot, "lf$bodyLayer", 16, 32,
            "-4.0f, 0.0f, -2.0f", "8", "0.0f, 0.0f, 0.0f", texH);
        cLayerBox(b, cube, addBox, setPivot, "lf$armRLayer", 40, 32,
            "1.0f - w, -2.0f, -2.0f", "w", "-5.0f, ay, 0.0f", texH);
        cLayerBox(b, cube, addBox, setPivot, "lf$armLLayer", 48, 48,
            "-1.0f, -2.0f, -2.0f", "w", "5.0f, ay, 0.0f", texH);
        cLayerBox(b, cube, addBox, setPivot, "lf$legRLayer", 0, 32,
            "-2.0f, 0.0f, -2.0f", "4", "-2.0f, 12.0f, 0.0f", texH);
        cLayerBox(b, cube, addBox, setPivot, "lf$legLLayer", 0, 48,
            "-2.0f, 0.0f, -2.0f", "4", "2.0f, 12.0f, 0.0f", texH);
        // the ModelRenderer ctor self-registers into the owning model's boxList -
        // era C ModelBiped.render draws its seven boxes EXPLICITLY, so the loop
        // over boxList (ModelBase.render(F)V, used by the first-person arm pass
        // and other single-float callers) would also draw the shells in passes
        // they do not belong to (the underwater tint blob / FP color leak). Pull
        // them back out: lf$renderLayers is the one and only shell draw site.
        b.append("this.").append(boxList).append(".remove(lf$bodyLayer); ");
        b.append("this.").append(boxList).append(".remove(lf$armRLayer); ");
        b.append("this.").append(boxList).append(".remove(lf$armLLayer); ");
        b.append("this.").append(boxList).append(".remove(lf$legRLayer); ");
        b.append("this.").append(boxList).append(".remove(lf$legLLayer); ");
        // armor-model clones (grow 0.5/1.0) never show the shells
        b.append("if (g != 0.0f) { lf$bodyLayer.").append(showModel).append(" = false; ");
        b.append("lf$armRLayer.").append(showModel).append(" = false; lf$armLLayer.").append(showModel).append(" = false; ");
        b.append("lf$legRLayer.").append(showModel).append(" = false; lf$legLLayer.").append(showModel).append(" = false; } }");
        return b.toString();
    }

    private static void cLayerBox(StringBuffer b, String cube, String addBox, String setPivot,
            String fld, int u, int v, String xyz, String w, String pivot, String texH) {
        b.append(fld).append(" = new ").append(cube).append("(this, ").append(u).append(", ").append(v).append("); ");
        // the shell UVs live in rows 32-64 of the upgraded sheet: the cube's own
        // textureHeight default (32) must be raised BEFORE addBox bakes the faces
        b.append(fld).append(".").append(texH).append(" = 64.0f; ");
        b.append(fld).append(".").append(addBox).append("(").append(xyz).append(", ").append(w)
            .append(", 12, 4, gr); ");
        b.append(fld).append(".").append(setPivot).append("(").append(pivot).append("); ");
    }

    /** The five shell draws + rotation sync, called once from the render
     * method (b1.8+ native alpha test discards the unpainted band texels). */
    private static String renderLayersSrc(String renderName) {
        return "public void lf$renderLayers(float g) { if (lf$bodyLayer == null) return; lf$syncLayers(); "
            + "lf$bodyLayer." + renderName + "(g); lf$armRLayer." + renderName + "(g); "
            + "lf$armLLayer." + renderName + "(g); lf$legRLayer." + renderName + "(g); "
            + "lf$legLLayer." + renderName + "(g); }";
    }

    /**
     * Era C showModel: the positive draw gate in ModelRenderer.render(F)V. The
     * b1.8 shape is `if (!showModel) return;` (getfield; ifne; return) - the
     * same as era A. The neighbouring `if (field_1402_i) return;` hide flag is
     * the mirror image (getfield; ifeq; return) and the private compiled flag
     * (ifeq into the body) must not be picked: an ifeq is a positive gate ONLY
     * when it jumps over a body (not when it sits over a return), an ifne is a
     * positive gate only when it sits over a return. Exactly one public
     * candidate is required - two would be ambiguous.
     */
    static String showModelNameC(ClassFile cf) {
        java.util.HashSet pubBool = new java.util.HashSet();
        Iterator fis = cf.getFields().iterator();
        while (fis.hasNext()) {
            FieldInfo fi = (FieldInfo) fis.next();
            if ("Z".equals(fi.getDescriptor()) && (fi.getAccessFlags() & AccessFlag.PUBLIC) != 0) {
                pubBool.add(fi.getName());
            }
        }
        MethodInfo target = null;
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            MethodInfo mi = (MethodInfo) ms.next();
            if ("(F)V".equals(mi.getDescriptor()) && mi.getCodeAttribute() != null) {
                target = mi;
                break;
            }
        }
        if (target == null) {
            return null;
        }
        ConstPool cp = target.getConstPool();
        CodeIterator ci = target.getCodeAttribute().iterator();
        String found = null;
        try {
            while (ci.hasNext()) {
                int p = ci.next();
                if (ci.byteAt(p) != 180) {
                    continue;
                }
                int idx = ci.u16bitAt(p + 1);
                if (cp.getTag(idx) != ConstPool.CONST_Fieldref || !"Z".equals(cp.getFieldrefType(idx))) {
                    continue;
                }
                String fname = cp.getFieldrefName(idx);
                if (!pubBool.contains(fname)) {
                    continue;
                }
                int q = ci.next();
                int qop = ci.byteAt(q);
                if (qop != 153 && qop != 154) {
                    continue;
                }
                int r = ci.next();
                boolean isRet = ci.byteAt(r) == 177;
                // ifne over return = `if (!flag) return;` (show gate);
                // ifeq NOT over return = `if (flag) { body }` (show gate)
                boolean gate = (qop == 154) == isRet;
                if (gate) {
                    if (found != null) {
                        return null;
                    }
                    found = fname;
                }
            }
        } catch (Exception e) {
            return null;
        }
        return found;
    }

    /**
     * Era C layer anchors resolved from raw bytes - the single source of truth
     * for the shell route. modelSurgeryC wires from it (computed before the
     * textureHeight mutation shifts the ctor), and fpArmSurgeryC re-derives it
     * from the pool's untransformed model class to gate the first-person sleeve
     * hook: the render class loads before the model class, so the two
     * transformers cannot coordinate through runtime state. A null plan means
     * the anchors are incomplete (or a member javassist must compile is not
     * public): the shells stay off.
     */
    static final class PlanC {
        String bodyF, armRF, armLF, legRF, legLF;
        String addBox, setPivot, showModel, boxListF, texH, renderName;
        String driverName, driverDesc;
        ArrayList rotNames;
        MethodInfo renderMi;
        int renderRet, pushPos, pushLen;
    }

    static PlanC layersPlanC(ClassFile cf, ClassFile cubeCf, ClassFile baseCf, String cube) {
        try {
            ConstPool cp = cf.getConstPool();
            int[][] sites = eraCSites(cf, cube);
            if (sites == null) {
                return null;
            }
            String texH = cubeTexHeight(cubeCf, cube);
            if (texH == null) {
                return null;
            }
            // box field names: the putfield operand at each ctor box site
            MethodInfo ctor = null;
            Iterator ms = cf.getMethods().iterator();
            String ctorDesc = "(L" + cf.getSuperclass() + ";II)V";
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!mi.isConstructor() || mi.getCodeAttribute() == null) {
                    continue;
                }
                if (Skin64Addon.countBoxInitsC(mi.getCodeAttribute(), cp, cube, ctorDesc) == 9) {
                    ctor = mi;
                    break;
                }
            }
            if (ctor == null) {
                return null;
            }
            CodeIterator cci = ctor.getCodeAttribute().iterator();
            String[] boxF = new String[sites.length];
            for (int i = 0; i < sites.length; i++) {
                boxF[i] = cp.getFieldrefName(cci.u16bitAt(sites[i][4] + 1));
            }
            // map the five base boxes by their verified classic origins
            PlanC p = new PlanC();
            p.texH = texH;
            for (int i = 0; i < sites.length; i++) {
                int u = sites[i][1], v = sites[i][3];
                if (boxF[i] == null) {
                    continue;
                }
                if (u == 16 && v == 16) {
                    p.bodyF = boxF[i];
                } else if (u == 40 && v == 16) {
                    if (sites[i][5] >= 0) p.armLF = boxF[i]; else p.armRF = boxF[i];
                } else if (u == 0 && v == 16) {
                    if (sites[i][5] >= 0) p.legLF = boxF[i]; else p.legRF = boxF[i];
                }
            }
            p.addBox = cubeMethodName(cubeCf, "(FFFIIIF)V");
            p.setPivot = cubeMethodName(cubeCf, "(FFF)V");
            p.showModel = showModelNameC(cubeCf);
            // the base class's box registry (ModelBase's public List field):
            // unique List/ArrayList descriptor, else the layers skip
            if (baseCf != null) {
                Iterator bif = baseCf.getFields().iterator();
                while (bif.hasNext()) {
                    FieldInfo fi = (FieldInfo) bif.next();
                    String d = fi.getDescriptor();
                    if (d.equals("Ljava/util/List;") || d.equals("Ljava/util/ArrayList;")) {
                        if (p.boxListF != null) {
                            p.boxListF = null;
                            break;
                        }
                        p.boxListF = fi.getName();
                    }
                }
            }
            // render method: >=6 (getfield box; float load; cube (F)V) triples;
            // driver: the setRotationAngles-style pure field writer (5-6 cube
            // F fields written, no render triples - renderEars-style helpers
            // and the ctor drop out on the triples==0 / >=5 gates)
            String cubeInt = cube.replace('.', '/');
            MethodInfo renderMi = null, driverMi = null;
            int renderRet = -1, renderMref = -1, pushPos = -1, pushLen = 0;
            ArrayList rotNames = new ArrayList();
            Iterator ms2 = cf.getMethods().iterator();
            while (ms2.hasNext()) {
                MethodInfo mi = (MethodInfo) ms2.next();
                if (mi.getCodeAttribute() == null) {
                    continue;
                }
                CodeAttribute ca2 = mi.getCodeAttribute();
                CodeIterator ci2 = ca2.iterator();
                ArrayList pL = new ArrayList();
                ArrayList oL = new ArrayList();
                try {
                    while (ci2.hasNext()) {
                        int q = ci2.next();
                        pL.add(new Integer(q));
                        oL.add(new Integer(ci2.byteAt(q)));
                    }
                } catch (Exception e) {
                    continue;
                }
                int triples = 0, lastRet = -1, mref = -1, pp = -1, pl = 0;
                java.util.HashSet rotSet = new java.util.HashSet();
                try {
                    int mm = pL.size();
                    for (int k = 0; k < mm; k++) {
                        int op = ((Integer) oL.get(k)).intValue();
                        int q = ((Integer) pL.get(k)).intValue();
                        if (op == 177) {
                            lastRet = q;
                        } else if (op == 182 && k >= 2) {
                            int idx = ci2.u16bitAt(q + 1);
                            if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                && cube.equals(cp.getMethodrefClassName(idx).replace('/', '.'))
                                && "(F)V".equals(cp.getMethodrefType(idx))) {
                                int pop = ((Integer) oL.get(k - 1)).intValue();
                                int gop = ((Integer) oL.get(k - 2)).intValue();
                                if (gop == 180 && isFloatLoad(pop)) {
                                    int gp = ((Integer) pL.get(k - 2)).intValue();
                                    int fr = ci2.u16bitAt(gp + 1);
                                    if (cp.getTag(fr) == ConstPool.CONST_Fieldref
                                        && cf.getName().equals(cp.getFieldrefClassName(fr).replace('/', '.'))
                                        && ("L" + cubeInt + ";").equals(cp.getFieldrefType(fr))) {
                                        triples++;
                                        if (mref < 0) {
                                            mref = idx;
                                            pp = ((Integer) pL.get(k - 1)).intValue();
                                            pl = floatLoadLen(pop);
                                        }
                                    }
                                }
                            }
                        } else if (op == 181) {
                            int idx = ci2.u16bitAt(q + 1);
                            if (cp.getTag(idx) == ConstPool.CONST_Fieldref
                                && cube.equals(cp.getFieldrefClassName(idx).replace('/', '.'))
                                && "F".equals(cp.getFieldrefType(idx))) {
                                rotSet.add(cp.getFieldrefName(idx));
                            }
                        }
                    }
                } catch (Exception e) {
                    continue;
                }
                if (triples >= 6 && renderMi == null) {
                    renderMi = mi;
                    renderRet = lastRet;
                    renderMref = mref;
                    pushPos = pp;
                    pushLen = pl;
                } else if (triples == 0 && rotSet.size() >= 5 && rotSet.size() <= 6 && driverMi == null) {
                    driverMi = mi;
                    rotNames.addAll(rotSet);
                }
            }
            if (p.bodyF == null || p.armRF == null || p.armLF == null || p.legRF == null || p.legLF == null
                || p.addBox == null || p.setPivot == null || p.showModel == null || p.boxListF == null
                || renderMi == null || driverMi == null || renderRet < 0) {
                return null;
            }
            // javassist compiles the layer sources: every member it touches
            // must be public (b1.8 ModelRenderer is)
            Iterator fis = cubeCf.getFields().iterator();
            while (fis.hasNext()) {
                FieldInfo fi = (FieldInfo) fis.next();
                if ((fi.getName().equals(p.showModel) || fi.getName().equals(texH)
                        || rotNames.contains(fi.getName()))
                    && (fi.getAccessFlags() & AccessFlag.PUBLIC) == 0) {
                    return null;
                }
            }
            p.renderName = cp.getMethodrefName(renderMref);
            Iterator fms = cubeCf.getMethods().iterator();
            while (fms.hasNext()) {
                MethodInfo cmi = (MethodInfo) fms.next();
                String d = cmi.getDescriptor();
                // descriptor-precise: a bare (F)V match would also hit
                // the PRIVATE compileDisplayList (b1.8 d) and veto
                // everything; same for the addBox/setPivot overloads
                boolean touch = (cmi.isConstructor() && (ctorDesc).equals(d))
                    || ("(FFFIIIF)V".equals(d) && p.addBox.equals(cmi.getName()))
                    || ("(FFF)V".equals(d) && p.setPivot.equals(cmi.getName()))
                    || ("(F)V".equals(d) && p.renderName.equals(cmi.getName()));
                if (touch && (cmi.getAccessFlags() & AccessFlag.PUBLIC) == 0) {
                    return null;
                }
            }
            p.rotNames = rotNames;
            p.renderMi = renderMi;
            p.renderRet = renderRet;
            p.pushPos = pushPos;
            p.pushLen = pushLen;
            p.driverName = driverMi.getName();
            p.driverDesc = driverMi.getDescriptor();
            return p;
        } catch (Exception e) {
            return null;
        }
    }

    static CtTransformer modelSurgeryC(final String cube) {
        return modelSurgeryC(cube, false, false);
    }

    static CtTransformer modelSurgeryC(final String cube, final boolean slimC) {
        return modelSurgeryC(cube, slimC, false);
    }

    static CtTransformer modelSurgeryC(final String cube, final boolean slimC, final boolean layersC) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                int[][] sites = eraCSites(cf, cube);
                if (sites == null) {
                    Logger.error("skin64: " + cc.getName() + " is not the verified 9-box ModelRenderer biped, leaving it alone.");
                    return;
                }
                CtClass cubeCt = cc.getClassPool().get(cube);
                String texH = cubeTexHeight(cubeCt.getClassFile(), cube);
                if (texH == null) {
                    Logger.error("skin64: textureHeight field not found in " + cube + ", leaving " + cc.getName() + " alone.");
                    return;
                }
                int cubeX = cp.addClassInfo(cube.replace('.', '/'));
                int texHRef = cp.addFieldrefInfo(cubeX, texH, "F");
                int idx64 = cp.addFloatInfo(64.0f);
                byte[] texBlock;
                if (idx64 < 256) {
                    texBlock = new byte[]{42, (byte) 180, 0, 0, 18, (byte) idx64, (byte) 181, 0, 0};
                } else {
                    texBlock = new byte[]{42, (byte) 180, 0, 0, 19, (byte) (idx64 >> 8), (byte) idx64, (byte) 181, 0, 0};
                }
                int arm = -1, leg = -1;
                for (int i = 1; i < sites.length; i++) {
                    if (sites[i][5] >= 0) {
                        if (sites[i][1] == 40) {
                            arm = i;
                        } else {
                            leg = i;
                        }
                    }
                }

                MethodInfo ctor = null;
                Iterator ms = cf.getMethods().iterator();
                String ctorDesc = "(L" + cf.getSuperclass() + ";II)V";
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    if (!mi.isConstructor() || mi.getCodeAttribute() == null) {
                        continue;
                    }
                    if (Skin64Addon.countBoxInitsC(mi.getCodeAttribute(), cp, cube, ctorDesc) == 9) {
                        ctor = mi;
                        break;
                    }
                }
                if (ctor == null) {
                    Logger.error("skin64: 9-box ctor vanished in " + cc.getName() + ", leaving it alone.");
                    return;
                }
                CodeAttribute ca = ctor.getCodeAttribute();
                CodeIterator ci = ca.iterator();
                // the layer anchors are resolved from the raw bytes BEFORE the
                // textureHeight mutation shifts the ctor (layersPlanC re-scans
                // the same unmutated shape the fp-arm transformer will see on
                // the pool's copy of this class)
                PlanC plan = null;
                if (layersC) {
                    ClassFile baseCf = null;
                    try {
                        baseCf = cc.getClassPool().get(cf.getSuperclass()).getClassFile();
                    } catch (Exception e) {
                        baseCf = null;
                    }
                    plan = layersPlanC(cf, cubeCt.getClassFile(), baseCf, cube);
                }
                for (int i = sites.length - 1; i >= 0; i--) {
                    int[] s = sites[i];
                    int shift = 0;
                    if (i == arm || i == leg) {
                        // all byte writes sit before the putfield, so do them
                        // before the textureHeight gap is inserted at s[4]+3
                        ci.writeByte(3, s[5]);                    // mirror off
                        ci.writeByte(48, s[2] + 1);               // v 16 -> 48
                        if (i == arm) {
                            ci.writeByte(32, s[0] + 1);           // u 40 -> 32 (bipush)
                        } else if (ci.byteAt(s[0]) == 16) {
                            ci.writeByte(16, s[0] + 1);           // u 0 -> 16 (bipush)
                        } else {
                            ci.insertGap(s[0], 1);                // iconst_0 -> bipush 16
                            ci.writeByte(16, s[0]);
                            ci.writeByte(16, s[0] + 1);
                            shift = 1;                            // everything after s[0] moved
                        }
                    }
                    if (i > 0) {
                        int put = s[4] + shift;
                        int fref = ci.u16bitAt(put + 1);
                        byte[] blk = texBlock;
                        if (blk.length == 9) {
                            blk[2] = (byte) (fref >> 8);
                            blk[3] = (byte) fref;
                            blk[7] = (byte) (texHRef >> 8);
                            blk[8] = (byte) texHRef;
                        } else {
                            blk[3] = (byte) (fref >> 8);
                            blk[4] = (byte) fref;
                            blk[8] = (byte) (texHRef >> 8);
                            blk[9] = (byte) texHRef;
                        }
                        ci.insertGap(put + 3, blk.length);
                        for (int j = 0; j < blk.length; j++) {
                            ci.writeByte(blk[j] & 0xFF, put + 3 + j);
                        }
                    }
                }
                ca.setMaxStack(ca.getMaxStack() + 2);
                Logger.info("[skin64] modelC " + cc.getName() + ": left limbs -> (32,48)/(16,48), textureHeight=" + texH
                    + " -> 64 on 8 boxes (cloak stays 32).");

                boolean layersOn = plan != null;
                if (layersOn) {
                        // 1) ctor: lf$initLayers(grow, 4) before the final return -
                        // the slim copies made below inherit the call and retarget
                        // the width to their own slot
                        int ilMref = cp.addMethodrefInfo(cp.getThisClassInfo(),
                            cp.addNameAndTypeInfo("lf$initLayers", "(FI)V"));
                        int lastRet = -1;
                        CodeIterator cci = ca.iterator();
                        try {
                            while (cci.hasNext()) {
                                int p = cci.next();
                                if (cci.byteAt(p) == 177) {
                                    lastRet = p;
                                }
                            }
                        } catch (Exception e) {
                            lastRet = -1;
                        }
                        if (lastRet < 0) {
                            layersOn = false;
                        } else {
                            cci.insertGap(lastRet, 6);
                            cci.writeByte(42, lastRet);             // aload_0
                            cci.writeByte(35, lastRet + 1);         // fload_1 (grow)
                            cci.writeByte(7, lastRet + 2);          // iconst_4 (steve width)
                            cci.writeByte(182, lastRet + 3);
                            cci.write16bit(ilMref, lastRet + 4);
                        }
                    }
                    if (layersOn) {
                        // 2) render: lf$renderLayers(grow) before the final return
                        // (the sync + five shell draws live in the method body;
                        // b1.8 runs a native alpha test, no GL bracket needed)
                        byte[] push = new byte[plan.pushLen];
                        System.arraycopy(plan.renderMi.getCodeAttribute().getCode(), plan.pushPos, push, 0, plan.pushLen);
                        int rlMref = cp.addMethodrefInfo(cp.getThisClassInfo(),
                            cp.addNameAndTypeInfo("lf$renderLayers", "(F)V"));
                        CodeIterator rci = plan.renderMi.getCodeAttribute().iterator();
                        rci.insertGap(plan.renderRet, 2 + plan.pushLen + 3);
                        rci.writeByte(42, plan.renderRet);
                        for (int j = 0; j < plan.pushLen; j++) {
                            rci.writeByte(push[j] & 0xFF, plan.renderRet + 1 + j);
                        }
                        rci.writeByte(182, plan.renderRet + 1 + plan.pushLen);
                        rci.write16bit(rlMref, plan.renderRet + 2 + plan.pushLen);
                        // 3) fields then sources (every scan iteration is done)
                        addLayerField(cc, cubeCt, "lf$bodyLayer");
                        addLayerField(cc, cubeCt, "lf$armRLayer");
                        addLayerField(cc, cubeCt, "lf$armLLayer");
                        addLayerField(cc, cubeCt, "lf$legRLayer");
                        addLayerField(cc, cubeCt, "lf$legLLayer");
                        cc.addMethod(CtNewMethod.make(initLayersCSrc(cube, plan.addBox, plan.setPivot,
                            plan.showModel, plan.texH, plan.boxListF), cc));
                        cc.addMethod(CtNewMethod.make(syncLayersSrc(plan.rotNames, plan.bodyF, plan.armRF,
                            plan.armLF, plan.legRF, plan.legLF), cc));
                        cc.addMethod(CtNewMethod.make(renderLayersSrc(plan.renderName), cc));
                        cc.addMethod(CtNewMethod.make(setLayersSrc(plan.showModel), cc));
                        cc.addMethod(CtNewMethod.make(fpArmCSrc(plan.renderName), cc));
                        Logger.info("[skin64] modelC " + cc.getName() + ": 5 layer boxes wired ("
                            + plan.addBox + "/" + plan.setPivot + "/" + plan.showModel + ", rot "
                            + plan.rotNames.size() + ", render ." + plan.renderMi.getName()
                            + "), fp sleeve helper armed.");
                        if (Agent.getBooleanSetting("lf.skin64.dumpLayers", false)) {
                            StringBuffer px = new StringBuffer();
                            for (int j = 0; j < plan.pushLen; j++) {
                                px.append(push[j] & 0xFF).append(" ");
                            }
                            Logger.info("[skin64] dump: driver=" + plan.driverName + plan.driverDesc
                                + " renderDesc=" + plan.renderMi.getDescriptor() + " push=[" + px + "]"
                                + " rots=" + plan.rotNames + " boxList=" + plan.boxListF);
                        }
                    } else if (layersC) {
                        Logger.info("[skin64] modelC " + cc.getName()
                            + ": layer anchors absent, hat stays the only overlay.");
                    }
                if (slimC) {
                    modelCCtorCopies(cf, cp, ctor, cube, cc.getName());
                }
            }
        };
    }

    /** First-person sleeve helper for era C: RenderPlayer.renderArm draws the
     * armR box directly (bypassing the model render method where the shell
     * lines live); fpArmSurgeryC wires this call at that site. The sync runs
     * here because the FP pass setRotationAngles'd the bases without the
     * shells following (the render-method hook never fires on that pass). */
    private static String fpArmCSrc(String renderName) {
        return "public void lf$fpArm(float f) { if (lf$armRLayer == null) return; lf$syncLayers(); "
            + "lf$armRLayer." + renderName + "(f); }";
    }

    /**
     * Era C first-person sleeve: RenderPlayer.renderArm (public void b()V in
     * b1.8/1.0.0-rc2) ends with `aload_0; getfield <this.modelField>; getfield
     * <model.armR>; <float push>; invokevirtual cube.render:(F)V; return` - a
     * direct single-box draw that bypasses the model render method where
     * lf$renderLayers lives, so the armR shell never reaches the first-person
     * view. Wire lf$fpArm before that return (no vDiv bracket: era C UVs are
     * per-box textureHeight). The methodref name is pinned to the plan's
     * render name: the sibling transform-only cube (F)V (b1.8 c - gates and
     * matrices but no glCallList) is what the item-in-hand passes call, and
     * drawing the shell there would double-render it against the model pass.
     * The layer plan is re-derived from the pool's raw model bytes (the render
     * class loads before the model class - no runtime coordination possible);
     * no plan, no hook. Zero or multiple matching sites also skip.
     */
    static CtTransformer fpArmSurgeryC(final String model, final String cube) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                String modelInt = model.replace('.', '/');
                String cubeInt = cube.replace('.', '/');
                String self = cc.getName();
                PlanC plan;
                try {
                    ClassFile modelCf = cc.getClassPool().get(model).getClassFile();
                    ClassFile cubeCf = cc.getClassPool().get(cube).getClassFile();
                    ClassFile baseCf = cc.getClassPool()
                        .get(modelCf.getSuperclass().replace('/', '.')).getClassFile();
                    plan = layersPlanC(modelCf, cubeCf, baseCf, cube);
                } catch (Exception e) {
                    plan = null;
                }
                if (plan == null) {
                    Logger.info("[skin64] fp-arm-c: layer anchors absent, first-person arm stays sleeveless.");
                    return;
                }
                ArrayList sites = new ArrayList(); // {ca, ret, fieldIdx, pushPos, pushLen}
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    CodeAttribute ca = ((MethodInfo) ms.next()).getCodeAttribute();
                    if (ca == null) {
                        continue;
                    }
                    byte[] code = ca.getCode();
                    CodeIterator ci0 = ca.iterator();
                    ArrayList starts = new ArrayList();
                    while (ci0.hasNext()) {
                        starts.add(new Integer(ci0.next()));
                    }
                    for (int t = 0; t + 5 < starts.size(); t++) {
                        int p0 = ((Integer) starts.get(t)).intValue();
                        int p1 = ((Integer) starts.get(t + 1)).intValue();
                        int p2 = ((Integer) starts.get(t + 2)).intValue();
                        int p3 = ((Integer) starts.get(t + 3)).intValue();
                        int p4 = ((Integer) starts.get(t + 4)).intValue();
                        int p5 = ((Integer) starts.get(t + 5)).intValue();
                        if ((code[p0] & 0xFF) != 42 || (code[p1] & 0xFF) != 180
                            || (code[p2] & 0xFF) != 180 || (code[p4] & 0xFF) != 182
                            || (code[p5] & 0xFF) != 177) {
                            continue;
                        }
                        int f1 = ((code[p1 + 1] & 0xFF) << 8) | (code[p1 + 2] & 0xFF);
                        if (cp.getTag(f1) != ConstPool.CONST_Fieldref
                            || !self.equals(cp.getFieldrefClassName(f1).replace('/', '.'))
                            || !("L" + modelInt + ";").equals(cp.getFieldrefType(f1))) {
                            continue;
                        }
                        int f2 = ((code[p2 + 1] & 0xFF) << 8) | (code[p2 + 2] & 0xFF);
                        if (cp.getTag(f2) != ConstPool.CONST_Fieldref
                            || !model.equals(cp.getFieldrefClassName(f2).replace('/', '.'))
                            || !("L" + cubeInt + ";").equals(cp.getFieldrefType(f2))) {
                            continue;
                        }
                        int op3 = code[p3] & 0xFF;
                        int pushLen;
                        if (op3 >= 11 && op3 <= 14) { // fconst_0..fconst_3
                            pushLen = 1;
                        } else if (op3 == 18) {
                            if (cp.getTag(code[p3 + 1] & 0xFF) != ConstPool.CONST_Float) {
                                continue;
                            }
                            pushLen = 2;
                        } else if (op3 == 19) {
                            if (cp.getTag(((code[p3 + 1] & 0xFF) << 8) | (code[p3 + 2] & 0xFF))
                                != ConstPool.CONST_Float) {
                                continue;
                            }
                            pushLen = 3;
                        } else {
                            continue;
                        }
                        int m2 = ((code[p4 + 1] & 0xFF) << 8) | (code[p4 + 2] & 0xFF);
                        if (cp.getTag(m2) != ConstPool.CONST_Methodref
                            || !cube.equals(cp.getMethodrefClassName(m2).replace('/', '.'))
                            || !"(F)V".equals(cp.getMethodrefType(m2))
                            || !plan.renderName.equals(cp.getMethodrefName(m2))) {
                            continue;
                        }
                        sites.add(new Object[]{ca, new Integer(p5), new Integer(f1),
                            new Integer(p3), new Integer(pushLen)});
                    }
                }
                if (sites.size() != 1) {
                    Logger.info("[skin64] fp-arm-c: " + sites.size() + " candidate site(s) in " + cc.getName()
                        + (sites.size() > 1 ? " - not touching." : "."));
                    return;
                }
                Object[] rec = (Object[]) sites.get(0);
                CodeAttribute ca = (CodeAttribute) rec[0];
                int retPos = ((Integer) rec[1]).intValue();
                int fieldIdx = ((Integer) rec[2]).intValue();
                int pushPos = ((Integer) rec[3]).intValue();
                int pushLen = ((Integer) rec[4]).intValue();
                byte[] push = new byte[pushLen]; // snapshot: insertGap invalidates the array
                System.arraycopy(ca.getCode(), pushPos, push, 0, pushLen);
                int fpRef = cp.addMethodrefInfo(cp.addClassInfo(modelInt),
                    cp.addNameAndTypeInfo("lf$fpArm", "(F)V"));
                CodeIterator ci = ca.iterator();
                ci.insertGap(retPos, 1 + 3 + pushLen + 3);
                int w = retPos;
                ci.writeByte(42, w);                                       // aload_0
                ci.writeByte(180, w + 1); ci.write16bit(fieldIdx, w + 2);  // getfield <this.model> (same operand)
                for (int k = 0; k < pushLen; k++) {
                    ci.writeByte(push[k] & 0xFF, w + 4 + k);               // the site's own scale push
                }
                w += 4 + pushLen;
                ci.writeByte(182, w); ci.write16bit(fpRef, w + 1);         // invokevirtual lf$fpArm
                // the inserted sequence transiently stacks model+float
                if (ca.getMaxStack() < 2) {
                    ca.setMaxStack(2);
                }
                Logger.info("[skin64] fp-arm-c: first-person sleeve wired in " + cc.getName()
                    + " (shell call @" + retPos + ").");
            }
        };
    }

    /**
     * Era C limb-rebuild subclasses (b1.8+ ModelSkeleton: recreates the four
     * arm/leg boxes in its own ctor, overwriting the surgery done on the
     * inherited instances - the era-B subClassSurgery bug, ModelRenderer
     * edition). Same treatment as modelSurgeryC but on the subclass ctor's
     * four sites: the mirror boxes move to (32,48)/(16,48) with the mirror
     * flag off, and EVERY box gets textureHeight=64 (the pb(gr,II) ctor
     * copies the model's field, which the parent surgery never touches -
     * the subclass boxes would otherwise divide the upgraded sheet by 32).
     * Classes whose ctor does not match the 4-site two-mirror limb shape
     * (e.g. the armor stand) stay byte-identical.
     */
    static CtTransformer modelSubSurgeryC(final String cube, final String baseName) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                int[][] sites = eraCSites(cf, cube, 4, baseName);
                if (sites == null) {
                    return;
                }
                CtClass cubeCt = cc.getClassPool().get(cube);
                String texH = cubeTexHeight(cubeCt.getClassFile(), cube);
                if (texH == null) {
                    Logger.error("skin64: textureHeight field not found in " + cube + ", leaving " + cc.getName() + " alone.");
                    return;
                }
                int cubeX = cp.addClassInfo(cube.replace('.', '/'));
                int texHRef = cp.addFieldrefInfo(cubeX, texH, "F");
                int idx64 = cp.addFloatInfo(64.0f);
                byte[] texBlock;
                if (idx64 < 256) {
                    texBlock = new byte[]{42, (byte) 180, 0, 0, 18, (byte) idx64, (byte) 181, 0, 0};
                } else {
                    texBlock = new byte[]{42, (byte) 180, 0, 0, 19, (byte) (idx64 >> 8), (byte) idx64, (byte) 181, 0, 0};
                }
                int arm = -1, leg = -1;
                for (int i = 1; i < sites.length; i++) {
                    if (sites[i][5] >= 0) {
                        if (sites[i][1] == 40) {
                            arm = i;
                        } else {
                            leg = i;
                        }
                    }
                }
                MethodInfo ctor = null;
                Iterator ms = cf.getMethods().iterator();
                String ctorDesc = "(L" + baseName.replace('.', '/') + ";II)V";
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    if (!mi.isConstructor() || mi.getCodeAttribute() == null) {
                        continue;
                    }
                    if (Skin64Addon.countBoxInitsC(mi.getCodeAttribute(), cp, cube, ctorDesc) == sites.length) {
                        ctor = mi;
                        break;
                    }
                }
                if (ctor == null) {
                    return;
                }
                CodeAttribute ca = ctor.getCodeAttribute();
                CodeIterator ci = ca.iterator();
                for (int i = sites.length - 1; i >= 0; i--) {
                    int[] s = sites[i];
                    int shift = 0;
                    if (i == arm || i == leg) {
                        ci.writeByte(3, s[5]);                     // mirror off
                        ci.writeByte(48, s[2] + 1);                // v 16 -> 48
                        if (i == arm) {
                            ci.writeByte(32, s[0] + 1);            // u 40 -> 32 (bipush)
                        } else if (ci.byteAt(s[0]) == 16) {
                            ci.writeByte(16, s[0] + 1);            // u 0 -> 16 (bipush)
                        } else {
                            ci.insertGap(s[0], 1);                 // iconst_0 -> bipush 16
                            ci.writeByte(16, s[0]);
                            ci.writeByte(16, s[0] + 1);
                            shift = 1;
                        }
                    }
                    int put = s[4] + shift;
                    int fref = ci.u16bitAt(put + 1);
                    byte[] blk = texBlock;
                    if (blk.length == 9) {
                        blk[2] = (byte) (fref >> 8);
                        blk[3] = (byte) fref;
                        blk[7] = (byte) (texHRef >> 8);
                        blk[8] = (byte) texHRef;
                    } else {
                        blk[3] = (byte) (fref >> 8);
                        blk[4] = (byte) fref;
                        blk[8] = (byte) (texHRef >> 8);
                        blk[9] = (byte) texHRef;
                    }
                    ci.insertGap(put + 3, blk.length);
                    for (int j = 0; j < blk.length; j++) {
                        ci.writeByte(blk[j] & 0xFF, put + 3 + j);
                    }
                }
                ca.setMaxStack(ca.getMaxStack() + 2);
                Logger.info("[skin64] modelC sub " + cc.getName() + ": limb rebuild -> (32,48)/(16,48), textureHeight="
                    + texH + " -> 64 on " + sites.length + " boxes.");
            }
        };
    }

    /** ldc_w <floatIdx>; putstatic <fref> - 6 bytes, into a 6-byte gap at pos. */
    private static void writePutstatic(CodeIterator ci, int pos, int floatIdx, int fref) {        ci.writeByte(19, pos);
        ci.write16bit(floatIdx, pos + 1);
        ci.writeByte(179, pos + 3);
        ci.write16bit(fref, pos + 4);
    }

    // ---- A-route layer helpers ----

    /** First method name with the given descriptor (cube addBox/pivot/render). */
    private static String cubeMethodName(ClassFile cf, String desc) {
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            MethodInfo mi = (MethodInfo) ms.next();
            if (desc.equals(mi.getDescriptor())) {
                return mi.getName();
            }
        }
        return null;
    }

    /**
     * showModel: the boolean the cube render method (F)V gates on such that
     * FALSE skips the draw (0629 f, 0223 e, 0630 h - a later boolean may be an
     * inverted hide flag, so the ifne-over-return shape is required, not just
     * the first boolean read).
     */
    private static String showModelName(ClassFile cf) {
        MethodInfo target = null;
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            MethodInfo mi = (MethodInfo) ms.next();
            if ("(F)V".equals(mi.getDescriptor()) && mi.getCodeAttribute() != null) {
                target = mi;
                break;
            }
        }
        if (target == null) {
            return null;
        }
        ConstPool cp = target.getConstPool();
        CodeIterator ci = target.getCodeAttribute().iterator();
        try {
            int lastBool = -1;
            while (ci.hasNext()) {
                int p = ci.next();
                int op = ci.byteAt(p);
                if (op == 180) {
                    int idx = ci.u16bitAt(p + 1);
                    if (cp.getTag(idx) == ConstPool.CONST_Fieldref && "Z".equals(cp.getFieldrefType(idx))) {
                        lastBool = p;
                    }
                } else if (op == 154 && lastBool == p - 3) { // ifne right after the read
                    int ret = ci.next();
                    if (ci.byteAt(ret) == 177) { // return on the false side
                        int idx = ci.u16bitAt(lastBool + 1);
                        return cp.getFieldrefName(idx);
                    }
                    lastBool = -1;
                }
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    /**
     * Premain pre-check for the A-route layer boxes: mirrors the layers
     * detection inside modelSurgery against the raw jar bytes, so patch() can
     * drop lf.proxy.overlayOuterBodyToBase before SkinUtils snapshots it -
     * with the real 3D layer boxes armed, the proxy bake would double-render
     * the layer bands onto the base bands. Must stay in sync with modelSurgery
     * (same decisions, same order); any deviation or parse error returns false.
     */
    static boolean layersPlan(ClassFile modelCf, ClassFile cubeCf, String model, String cube) {
        try {
            ConstPool cp = modelCf.getConstPool();
            String cubeInt = cube.replace('.', '/');
            MethodInfo ctor = null;
            Iterator ms = modelCf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!mi.isConstructor()) {
                    continue;
                }
                CodeAttribute ca = mi.getCodeAttribute();
                if (ca != null) {
                    int bc = Skin64Addon.countBoxInits(cp, ca, cube);
                    if (bc == 7 || bc == 9) {
                        ctor = mi;
                        break;
                    }
                }
            }
            if (ctor == null) {
                return false;
            }
            CodeAttribute ca = ctor.getCodeAttribute();
            CodeIterator ci = ca.iterator();
            ArrayList pList = new ArrayList();
            ArrayList oList = new ArrayList();
            while (ci.hasNext()) {
                int p = ci.next();
                pList.add(new Integer(p));
                oList.add(new Integer(ci.byteAt(p)));
            }
            ArrayList boxes = new ArrayList();
            ArrayList mirrorFields = new ArrayList();
            ArrayList boxFields = new ArrayList();
            int lastReturn = -1;
            int m = pList.size();
            for (int k = 0; k < m; k++) {
                int op = ((Integer) oList.get(k)).intValue();
                int p = ((Integer) pList.get(k)).intValue();
                if (op == 177) {
                    lastReturn = p;
                }
                if (op == 187 && k + 4 < m && cube.equals(cp.getClassInfo(ci.u16bitAt(p + 1)).replace('/', '.'))
                    && ((Integer) oList.get(k + 1)).intValue() == 89
                    && isIntLoad(((Integer) oList.get(k + 2)).intValue())
                    && isIntLoad(((Integer) oList.get(k + 3)).intValue())
                    && ((Integer) oList.get(k + 4)).intValue() == 183) {
                    int ip = ((Integer) pList.get(k + 4)).intValue();
                    int mr = ci.u16bitAt(ip + 1);
                    if (cp.getTag(mr) == ConstPool.CONST_Methodref
                        && cube.equals(cp.getMethodrefClassName(mr))
                        && "<init>".equals(cp.getMethodrefName(mr))
                        && "(II)V".equals(cp.getMethodrefType(mr))) {
                        int uPos = ((Integer) pList.get(k + 2)).intValue();
                        int vPos = ((Integer) pList.get(k + 3)).intValue();
                        boxes.add(new int[]{uPos,
                            intLoadValue(ci, ((Integer) oList.get(k + 2)).intValue(), uPos),
                            vPos,
                            intLoadValue(ci, ((Integer) oList.get(k + 3)).intValue(), vPos), -1});
                        mirrorFields.add(null);
                        String bf = null;
                        if (k + 5 < m && ((Integer) oList.get(k + 5)).intValue() == 181) {
                            int fr2 = ci.u16bitAt(((Integer) pList.get(k + 5)).intValue() + 1);
                            if (cp.getTag(fr2) == ConstPool.CONST_Fieldref
                                && ("L" + cubeInt + ";").equals(cp.getFieldrefType(fr2))
                                && model.equals(cp.getFieldrefClassName(fr2).replace('/', '.'))) {
                                bf = cp.getFieldrefName(fr2);
                            }
                        }
                        boxFields.add(bf);
                    }
                }
                if (op == 4 && k + 1 < m && ((Integer) oList.get(k + 1)).intValue() == 181
                    && !boxes.isEmpty()) {
                    int pp = ((Integer) pList.get(k + 1)).intValue();
                    int fr = ci.u16bitAt(pp + 1);
                    if (cp.getTag(fr) == ConstPool.CONST_Fieldref
                        && cube.equals(cp.getFieldrefClassName(fr))
                        && "Z".equals(cp.getFieldrefType(fr))) {
                        int[] b = (int[]) boxes.get(boxes.size() - 1);
                        if (b[4] < 0) {
                            b[4] = p;
                            mirrorFields.set(boxes.size() - 1, cp.getFieldrefName(fr));
                        }
                    }
                }
            }
            if ((boxes.size() != 7 && boxes.size() != 9) || lastReturn < 0) {
                return false;
            }
            int arm = -1, leg = -1, mirrors = 0;
            String mirrorName = null;
            for (int b = 0; b < boxes.size(); b++) {
                int[] box = (int[]) boxes.get(b);
                if (box[4] < 0) {
                    continue;
                }
                mirrors++;
                String fn = (String) mirrorFields.get(b);
                if (mirrorName == null) {
                    mirrorName = fn;
                } else if (!mirrorName.equals(fn)) {
                    mirrorName = null;
                    break;
                }
                if (box[1] == 40 && box[3] == 16) {
                    arm = b;
                } else if (box[1] == 0 && box[3] == 16) {
                    leg = b;
                }
            }
            if (mirrors != 2 || arm < 0 || leg < 0 || mirrorName == null) {
                return false;
            }
            int[] ab = (int[]) boxes.get(arm);
            int[] lb = (int[]) boxes.get(leg);
            if (ci.byteAt(ab[0]) != 16 || ci.byteAt(ab[2]) != 16 || ci.byteAt(lb[2]) != 16
                || (ci.byteAt(lb[0]) != 16 && ci.byteAt(lb[0]) != 3)) {
                return false;
            }
            String bodyF = null, armRF = null, armLF = null, legRF = null, legLF = null;
            for (int b = 0; b < boxes.size(); b++) {
                int[] box = (int[]) boxes.get(b);
                String fn = (String) boxFields.get(b);
                if (fn == null) {
                    continue;
                }
                if (box[1] == 16 && box[3] == 16) {
                    bodyF = fn;
                } else if (box[1] == 40 && box[3] == 16) {
                    if (box[4] >= 0) armLF = fn; else armRF = fn;
                } else if (box[1] == 0 && box[3] == 16) {
                    if (box[4] >= 0) legLF = fn; else legRF = fn;
                }
            }
            if (bodyF == null || armRF == null || armLF == null || legRF == null || legLF == null) {
                return false;
            }
            String addBox = cubeMethodName(cubeCf, "(FFFIIIF)V");
            String setPivot = cubeMethodName(cubeCf, "(FFF)V");
            String showModel = showModelName(cubeCf);
            if (addBox == null || setPivot == null || showModel == null) {
                return false;
            }
            boolean haveRender = false, haveDriver = false;
            int renderRet = -1, driverRet = -1;
            ArrayList rotNames = new ArrayList();
            Iterator ms2 = modelCf.getMethods().iterator();
            while (ms2.hasNext()) {
                MethodInfo mi = (MethodInfo) ms2.next();
                if (!"(FFFFFF)V".equals(mi.getDescriptor()) || mi.getCodeAttribute() == null) {
                    continue;
                }
                CodeAttribute ca2 = mi.getCodeAttribute();
                CodeIterator ci2 = ca2.iterator();
                byte[] code = ca2.getCode();
                ArrayList pL = new ArrayList();
                ArrayList oL = new ArrayList();
                while (ci2.hasNext()) {
                    int p = ci2.next();
                    pL.add(new Integer(p));
                    oL.add(new Integer(code[p] & 0xFF));
                }
                int triples = 0, lastRet = -1;
                java.util.HashSet rotSet = new java.util.HashSet();
                int mm = pL.size();
                for (int k = 0; k < mm; k++) {
                    int op = ((Integer) oL.get(k)).intValue();
                    int p = ((Integer) pL.get(k)).intValue();
                    if (op == 177) {
                        lastRet = p;
                    } else if (op == 182 && k >= 2) {
                        int idx = ci2.u16bitAt(p + 1);
                        if (cp.getTag(idx) == ConstPool.CONST_Methodref
                            && cube.equals(cp.getMethodrefClassName(idx).replace('/', '.'))
                            && "(F)V".equals(cp.getMethodrefType(idx))) {
                            int pop = ((Integer) oL.get(k - 1)).intValue();
                            int gop = ((Integer) oL.get(k - 2)).intValue();
                            if (gop == 180 && isFloatLoad(pop)) {
                                int gp = ((Integer) pL.get(k - 2)).intValue();
                                int fr = ci2.u16bitAt(gp + 1);
                                if (cp.getTag(fr) == ConstPool.CONST_Fieldref
                                    && model.equals(cp.getFieldrefClassName(fr).replace('/', '.'))
                                    && ("L" + cubeInt + ";").equals(cp.getFieldrefType(fr))) {
                                    triples++;
                                }
                            }
                        }
                    } else if (op == 181) {
                        int idx = ci2.u16bitAt(p + 1);
                        if (cp.getTag(idx) == ConstPool.CONST_Fieldref
                            && cube.equals(cp.getFieldrefClassName(idx).replace('/', '.'))
                            && "F".equals(cp.getFieldrefType(idx))) {
                            rotSet.add(cp.getFieldrefName(idx));
                        }
                    }
                }
                if (triples >= 6 && !haveRender) {
                    haveRender = true;
                    renderRet = lastRet;
                } else if (rotSet.size() >= 2 && !haveDriver) {
                    haveDriver = true;
                    driverRet = lastRet;
                    rotNames.addAll(rotSet);
                }
            }
            if (!haveRender || !haveDriver || renderRet < 0 || driverRet < 0 || rotNames.size() > 6) {
                return false;
            }
            Iterator fis = cubeCf.getFields().iterator();
            while (fis.hasNext()) {
                FieldInfo fi = (FieldInfo) fis.next();
                if ((fi.getName().equals(showModel) || rotNames.contains(fi.getName()))
                    && (fi.getAccessFlags() & AccessFlag.PUBLIC) == 0) {
                    return false;
                }
            }
            Iterator fms = cubeCf.getMethods().iterator();
            while (fms.hasNext()) {
                MethodInfo cmi = (MethodInfo) fms.next();
                String d = cmi.getDescriptor();
                boolean touch = (cmi.isConstructor() && "(II)V".equals(d))
                    || addBox.equals(cmi.getName()) || setPivot.equals(cmi.getName());
                if (touch && (cmi.getAccessFlags() & AccessFlag.PUBLIC) == 0) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** fconst/ldc/ldc_w or any fload - instructions that push a float. */
    private static boolean isFloatLoad(int op) {
        return (op >= 11 && op <= 13) || op == 23 || (op >= 34 && op <= 37) || op == 18 || op == 19;
    }

    /** Byte length of a float push instruction. */
    private static int floatLoadLen(int op) {
        if ((op >= 11 && op <= 13) || (op >= 34 && op <= 37)) {
            return 1;
        }
        return (op == 18 || op == 23) ? 2 : 3;
    }

    private static void addLayerField(CtClass cc, CtClass cubeCt, String name) throws Exception {
        CtField f = new CtField(cubeCt, name, cc);
        f.setModifiers(Modifier.PUBLIC);
        cc.addField(f);
    }

    /**
     * The five 1.8 layer boxes (cct geometry, grow = base grow + 0.25). The
     * arm pivot y is a parameter so the slim ctor copy can pass the lowered
     * 2.5 alongside the base arm boxes.
     */
    private static String initLayersSrc(String cube, String addBox, String setPivot, String showModel) {
        StringBuffer b = new StringBuffer();
        // armY/dx follow the width exactly like the official cct: steve (w=4)
        // keeps dx=-3 / y=2.0, slim (w=3) gets dx=-2 / y=2.5.
        b.append("public void lf$initLayers(float g, int w) { float gr = g + 0.25f; float ay = 4.0f - 0.5f * w; ");
        appendLayerBox(b, cube, addBox, setPivot, "lf$bodyLayer", 16, 32,
            "-4.0f, 0.0f, -2.0f", "8", "0.0f, 0.0f, 0.0f");
        appendLayerBox(b, cube, addBox, setPivot, "lf$armRLayer", 40, 32,
            "1.0f - w, -2.0f, -2.0f", "w", "-5.0f, ay, 0.0f");
        appendLayerBox(b, cube, addBox, setPivot, "lf$armLLayer", 48, 48,
            "-1.0f, -2.0f, -2.0f", "w", "5.0f, ay, 0.0f");
        appendLayerBox(b, cube, addBox, setPivot, "lf$legRLayer", 0, 32,
            "-2.0f, 0.0f, -2.0f", "4", "-2.0f, 12.0f, 0.0f");
        appendLayerBox(b, cube, addBox, setPivot, "lf$legLLayer", 0, 48,
            "-2.0f, 0.0f, -2.0f", "4", "2.0f, 12.0f, 0.0f");
        // grow != 0 means an armor-model clone (main player/mob models are built
        // with grow 0.0, armor overlays with 0.5/1.0): the shells are born hidden.
        // The era A renderSurgery armor hook stays as the per-frame belt; era B
        // has no slim route and relies on this gate alone.
        b.append("if (g != 0.0f) { lf$bodyLayer.").append(showModel).append(" = false; ");
        b.append("lf$armRLayer.").append(showModel).append(" = false; lf$armLLayer.").append(showModel).append(" = false; ");
        b.append("lf$legRLayer.").append(showModel).append(" = false; lf$legLLayer.").append(showModel).append(" = false; } }");
        return b.toString();
    }

    private static void appendLayerBox(StringBuffer b, String cube, String addBox, String setPivot,
            String fld, int u, int v, String xyz, String w, String pivot) {
        b.append(fld).append(" = new ").append(cube).append("(").append(u).append(", ").append(v).append("); ");
        b.append(fld).append(".").append(addBox).append("(").append(xyz).append(", ").append(w)
            .append(", 12, 4, gr); ");
        b.append(fld).append(".").append(setPivot).append("(").append(pivot).append("); ");
    }

    /** First-person sleeve: draw only the armL shell (see modelSurgery). The
     * vDiv=64 write lives in the holder-side bytecode insertion, not here: the
     * face class may not be transformed yet when this source string compiles.
     * The classic FP site bakes + glCallLists the base arm cube directly - no
     * pivot translate, no rotation - so the shell must be drawn the same way;
     * calling the cube's render() would offset it by the arm pivot (live
     * c0.25_05: sleeve floated 0.31/0.125 units off the arm). */
    private static String fpArmSrc(String model, String cube, String bake, String listF,
            String compiledF, String gl11) {
        return "public static void lf$fpArm(" + model + " m) { " + cube + " c = m.lf$armLLayer; "
            + "if (c == null) return; if (!c." + compiledF + ") c." + bake + "(0.0625f); "
            + gl11 + ".glCallList(c." + listF + "); }";
    }

    /** FP bake triple: the cube's (F)V translateTo body (the one calling
     * glGenLists), its public int list field, its public boolean compiled
     * flag and the GL11 class name. Null when the shape differs. */
    private static String[] fpBakeNames(ClassFile cubeCf) {
        try {
            ConstPool cp = cubeCf.getConstPool();
            Iterator ms = cubeCf.getMethods().iterator();
            while (ms.hasNext()) {
                MethodInfo mi = (MethodInfo) ms.next();
                if (!"(F)V".equals(mi.getDescriptor()) || mi.getCodeAttribute() == null
                    || (mi.getAccessFlags() & AccessFlag.PUBLIC) == 0) {
                    continue;
                }
                CodeIterator ci = mi.getCodeAttribute().iterator();
                int gen = -1;
                String gl = null;
                while (ci.hasNext()) {
                    int p = ci.next();
                    if ((ci.byteAt(p) & 0xFF) != 184) {
                        continue;
                    }
                    int idx = ci.u16bitAt(p + 1);
                    if (cp.getTag(idx) == ConstPool.CONST_Methodref
                        && "glGenLists".equals(cp.getMethodrefName(idx))) {
                        gen = p;
                        gl = cp.getMethodrefClassName(idx).replace('/', '.');
                        break;
                    }
                }
                if (gen < 0) {
                    continue;
                }
                String list = null, compiled = null;
                while (ci.hasNext()) {
                    int p = ci.next();
                    if ((ci.byteAt(p) & 0xFF) != 181) { // putfield
                        continue;
                    }
                    int fr = ci.u16bitAt(p + 1);
                    if (cp.getTag(fr) != ConstPool.CONST_Fieldref) {
                        continue;
                    }
                    String d = cp.getFieldrefType(fr);
                    if ("I".equals(d)) {
                        list = cp.getFieldrefName(fr);
                    } else if ("Z".equals(d)) {
                        compiled = cp.getFieldrefName(fr);
                    }
                }
                if (list == null || compiled == null) {
                    continue;
                }
                boolean pub = false, pub2 = false;
                Iterator fis = cubeCf.getFields().iterator();
                while (fis.hasNext()) {
                    FieldInfo fi = (FieldInfo) fis.next();
                    if (fi.getName().equals(list)) {
                        pub = (fi.getAccessFlags() & AccessFlag.PUBLIC) != 0;
                    } else if (fi.getName().equals(compiled)) {
                        pub2 = (fi.getAccessFlags() & AccessFlag.PUBLIC) != 0;
                    }
                }
                if (pub && pub2) {
                    return new String[]{mi.getName(), list, compiled, gl};
                }
            }
        } catch (Exception e) {
            // fall through: the render()-based fallback stays
        }
        return null;
    }

    /**
     * Holder-side companion of lf$fpArm for the classic route (c0.30 family):
     * finds the first-person arm site - Player.getModel() returning the model,
     * immediately followed by a getfield of a cube-typed field, and the site's
     * glCallList within the next 40 bytes. Inserts DUP + invokestatic lf$fpArm
     * after the getModel call (the extra stack slot feeds the shell, the base
     * arm render proceeds untouched) and ldc 32.0f + putstatic lf$vDiv right
     * after the site's glCallList (restore the divisor the fpArm bracket set,
     * so the hat and every other cube keep baking /32). Zero or multiple
     * matching sites (indev has no first-person arm at all) skip cleanly.
     */
    static CtTransformer fpArmSurgery(final String model, final String cube, final String face) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                String modelInt = model.replace('.', '/');
                String cubeInt = cube.replace('.', '/');
                ArrayList sites = new ArrayList(); // {CodeAttribute, invokePos, callListPos, maxStack}
                int mvHits = 0, cfHits = 0;
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    CodeAttribute ca = ((MethodInfo) ms.next()).getCodeAttribute();
                    if (ca == null) {
                        continue;
                    }
                    byte[] code = ca.getCode();
                    // instruction-start table for boundary-correct forward scans
                    CodeIterator ci0 = ca.iterator();
                    ArrayList starts = new ArrayList();
                    while (ci0.hasNext()) {
                        starts.add(new Integer(ci0.next()));
                    }
                    CodeIterator ci = ca.iterator();
                    while (ci.hasNext()) {
                        int p = ci.next();
                        if ((code[p] & 0xFF) != 182) { // invokevirtual (unsigned)
                            continue;
                        }
                        int idx = ci.u16bitAt(p + 1);
                        if (cp.getTag(idx) != ConstPool.CONST_Methodref
                            || !("()L" + modelInt + ";").equals(cp.getMethodrefType(idx))) {
                            continue;
                        }
                        mvHits++;
                        // a cube-typed getfield of the model class within the next
                        // instructions, and the site's glCallList within 40 bytes -
                        // both walked on the instruction-start table
                        boolean cubeField = false;
                        int callPos = -1;
                        for (int t = 0; t < starts.size(); t++) {
                            int q = ((Integer) starts.get(t)).intValue();
                            if (q <= p) {
                                continue;
                            }
                            if (q >= p + 11) {
                                break;
                            }
                            if ((code[q] & 0xFF) == 180) { // getfield
                                int f = ((code[q + 1] & 0xFF) << 8) | (code[q + 2] & 0xFF);
                                if (cp.getTag(f) == ConstPool.CONST_Fieldref
                                    && cp.getFieldrefClassName(f).replace('/', '.').equals(model)
                                    && ("L" + cubeInt + ";").equals(cp.getFieldrefType(f))) {
                                    cubeField = true;
                                    cfHits++;
                                    break;
                                }
                            }
                        }
                        if (!cubeField) {
                            continue;
                        }
                        for (int t = 0; t < starts.size(); t++) {
                            int q = ((Integer) starts.get(t)).intValue();
                            if (q <= p) {
                                continue;
                            }
                            if (q >= p + 43) {
                                break;
                            }
                            if ((code[q] & 0xFF) == 184) { // invokestatic
                                int m2 = ((code[q + 1] & 0xFF) << 8) | (code[q + 2] & 0xFF);
                                if (cp.getTag(m2) == ConstPool.CONST_Methodref
                                    && "glCallList".equals(cp.getMethodrefName(m2))
                                    && cp.getMethodrefClassName(m2).replace('/', '.').endsWith("GL11")) {
                                    callPos = q;
                                    break;
                                }
                            }
                        }
                        if (callPos >= 0) {
                            sites.add(new Object[]{ca, new Integer(p), new Integer(callPos),
                                new Integer(ca.getMaxStack())});
                        }
                    }
                }
                if (sites.size() != 1) {
                    Logger.info("[skin64] fp-arm: " + sites.size() + " candidate site(s) in " + cc.getName()
                        + (", mvHits=" + mvHits + ", cfHits=" + cfHits + (sites.size() > 1 ? " - not touching." : ".")));
                    return;
                }
                Object[] rec = (Object[]) sites.get(0);
                CodeAttribute ca = (CodeAttribute) rec[0];
                int ip = ((Integer) rec[1]).intValue();
                int gp = ((Integer) rec[2]).intValue();
                int stackBefore = ((Integer) rec[3]).intValue();
                int fpRef = cp.addMethodrefInfo(cp.addClassInfo(modelInt),
                    cp.addNameAndTypeInfo("lf$fpArm", "(L" + modelInt + ";)V"));
                int vref = cp.addFieldrefInfo(cp.addClassInfo(face.replace('.', '/')), "lf$vDiv", "F");
                int i32 = cp.addFloatInfo(32.0f);
                int i64 = cp.addFloatInfo(64.0f);
                int rlen = i32 < 256 ? 5 : 6;
                int alen = (i64 < 256 ? 2 : 3) + 3 + 4;
                CodeIterator ci = ca.iterator();
                // vDiv=32 restore after the site's glCallList (3-byte instruction),
                // then the fpArm call after getModel - later offset first so the
                // earlier insertion is not shifted.
                ci.insertGap(gp + 3, rlen);
                int w = gp + 3;
                if (i32 < 256) {
                    ci.writeByte(18, w); ci.writeByte(i32, w + 1); w += 2;
                } else {
                    ci.writeByte(19, w); ci.write16bit(i32, w + 1); w += 3;
                }
                ci.writeByte(179, w); ci.write16bit(vref, w + 1); // putstatic lf$vDiv
                ci.insertGap(ip + 3, alen);
                w = ip + 3;
                if (i64 < 256) {
                    ci.writeByte(18, w); ci.writeByte(i64, w + 1); w += 2;
                } else {
                    ci.writeByte(19, w); ci.write16bit(i64, w + 1); w += 3;
                }
                ci.writeByte(179, w); ci.write16bit(vref, w + 1); // putstatic lf$vDiv = 64
                ci.writeByte(89, w + 3);                          // dup (keeps the model for the base arm getfield)
                ci.writeByte(184, w + 4);                         // invokestatic lf$fpArm
                ci.write16bit(fpRef, w + 5);
                // the dup transiently needs one more stack slot than the site had
                // (set once from the pre-insertion value: the two insertions both
                // grow the code, so a += here could double-apply)
                ca.setMaxStack(stackBefore + 1);
                Logger.info("[skin64] fp-arm: first-person sleeve wired in " + cc.getName()
                    + " (site @" + ip + ", vDiv restore @" + gp + ").");
            }
        };
    }

    /** First-person sleeve for the slim route: render only the armR shell with
     * the caller's scale (the drawFirstPersonHand site's own float). As in
     * fpArmSrc, the vDiv writes live in the holder-side insertion: the face
     * class may not be transformed yet when this source string compiles. */
    private static String fpHandSrc(String model, String cubeRender) {
        return "public static void lf$fpHand(" + model + " m, float f) { if (m.lf$armRLayer == null) return; "
            + "m.lf$armRLayer." + cubeRender + "(f); }";
    }

    /**
     * Holder-side companion of lf$fpHand for the indev/Alpha route: finds the
     * drawFirstPersonHand body - exactly aload_0; getfield <this.modelField>;
     * getfield <model.armR>; <float push>; invokevirtual cube:(F)V; return
     * (render(1.0f) in indev 0223, render(0.0625f) from infdev 0624 on) - and
     * brackets it: vDiv=64 at entry (the base arm's display list may bake here
     * first in a pure-FP session), then the shell call with a copy of the
     * site's own scale push before the return, and the vDiv=32 restore.
     * Alpha 1.1+/beta draw the FP arm through setRotationAngles into the
     * shell-wired model render method instead, so no site matches there and
     * those classes skip cleanly. Zero or multiple matches also skip.
     */
    static CtTransformer fpHandSurgery(final String model, final String cube, final String face) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                String modelInt = model.replace('.', '/');
                String cubeInt = cube.replace('.', '/');
                String self = cc.getName();
                ArrayList sites = new ArrayList(); // {ca, entry, ret, fieldIdx, pushPos, pushLen}
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    CodeAttribute ca = ((MethodInfo) ms.next()).getCodeAttribute();
                    if (ca == null) {
                        continue;
                    }
                    byte[] code = ca.getCode();
                    CodeIterator ci0 = ca.iterator();
                    ArrayList starts = new ArrayList();
                    while (ci0.hasNext()) {
                        starts.add(new Integer(ci0.next()));
                    }
                    for (int t = 0; t + 5 < starts.size(); t++) {
                        int p0 = ((Integer) starts.get(t)).intValue();
                        int p1 = ((Integer) starts.get(t + 1)).intValue();
                        int p2 = ((Integer) starts.get(t + 2)).intValue();
                        int p3 = ((Integer) starts.get(t + 3)).intValue();
                        int p4 = ((Integer) starts.get(t + 4)).intValue();
                        int p5 = ((Integer) starts.get(t + 5)).intValue();
                        if ((code[p0] & 0xFF) != 42 || (code[p1] & 0xFF) != 180
                            || (code[p2] & 0xFF) != 180 || (code[p4] & 0xFF) != 182
                            || (code[p5] & 0xFF) != 177) {
                            continue;
                        }
                        int f1 = ((code[p1 + 1] & 0xFF) << 8) | (code[p1 + 2] & 0xFF);
                        if (cp.getTag(f1) != ConstPool.CONST_Fieldref
                            || !self.equals(cp.getFieldrefClassName(f1).replace('/', '.'))
                            || !("L" + modelInt + ";").equals(cp.getFieldrefType(f1))) {
                            continue;
                        }
                        int f2 = ((code[p2 + 1] & 0xFF) << 8) | (code[p2 + 2] & 0xFF);
                        if (cp.getTag(f2) != ConstPool.CONST_Fieldref
                            || !model.equals(cp.getFieldrefClassName(f2).replace('/', '.'))
                            || !("L" + cubeInt + ";").equals(cp.getFieldrefType(f2))) {
                            continue;
                        }
                        int op3 = code[p3] & 0xFF;
                        int pushLen;
                        if (op3 >= 11 && op3 <= 14) { // fconst_0..fconst_3
                            pushLen = 1;
                        } else if (op3 == 18) {
                            if (cp.getTag(code[p3 + 1] & 0xFF) != ConstPool.CONST_Float) {
                                continue;
                            }
                            pushLen = 2;
                        } else if (op3 == 19) {
                            if (cp.getTag(((code[p3 + 1] & 0xFF) << 8) | (code[p3 + 2] & 0xFF))
                                != ConstPool.CONST_Float) {
                                continue;
                            }
                            pushLen = 3;
                        } else {
                            continue;
                        }
                        int m2 = ((code[p4 + 1] & 0xFF) << 8) | (code[p4 + 2] & 0xFF);
                        if (cp.getTag(m2) != ConstPool.CONST_Methodref
                            || !cube.equals(cp.getMethodrefClassName(m2).replace('/', '.'))
                            || !"(F)V".equals(cp.getMethodrefType(m2))) {
                            continue;
                        }
                        sites.add(new Object[]{ca, new Integer(p0), new Integer(p5),
                            new Integer(f1), new Integer(p3), new Integer(pushLen)});
                    }
                }
                if (sites.size() != 1) {
                    Logger.info("[skin64] fp-hand: " + sites.size() + " candidate site(s) in " + cc.getName()
                        + (sites.size() > 1 ? " - not touching." : "."));
                    return;
                }
                Object[] rec = (Object[]) sites.get(0);
                CodeAttribute ca = (CodeAttribute) rec[0];
                int entry = ((Integer) rec[1]).intValue();
                int retPos = ((Integer) rec[2]).intValue();
                int fieldIdx = ((Integer) rec[3]).intValue();
                int pushPos = ((Integer) rec[4]).intValue();
                int pushLen = ((Integer) rec[5]).intValue();
                byte[] code = ca.getCode();
                byte[] push = new byte[pushLen]; // snapshot: insertGap invalidates the array
                System.arraycopy(code, pushPos, push, 0, pushLen);
                int fpRef = cp.addMethodrefInfo(cp.addClassInfo(modelInt),
                    cp.addNameAndTypeInfo("lf$fpHand", "(L" + modelInt + ";F)V"));
                int vref = cp.addFieldrefInfo(cp.addClassInfo(face.replace('.', '/')), "lf$vDiv", "F");
                int i32 = cp.addFloatInfo(32.0f);
                int i64 = cp.addFloatInfo(64.0f);
                int headLen = (i64 < 256 ? 2 : 3) + 3;
                int tailLen = 1 + 3 + pushLen + 3 + (i32 < 256 ? 2 : 3) + 3;
                CodeIterator ci = ca.iterator();
                // tail (before the RETURN) first, then the vDiv=64 head at the
                // entry - later offset first so the earlier insertion is unshifted
                ci.insertGap(retPos, tailLen);
                int w = retPos;
                ci.writeByte(42, w);                                       // aload_0
                ci.writeByte(180, w + 1); ci.write16bit(fieldIdx, w + 2);  // getfield modelBipedMain (same operand)
                for (int k = 0; k < pushLen; k++) {
                    ci.writeByte(push[k] & 0xFF, w + 4 + k);               // the site's own scale push
                }
                w += 4 + pushLen;
                ci.writeByte(184, w); ci.write16bit(fpRef, w + 1);         // invokestatic lf$fpHand
                w += 3;
                if (i32 < 256) {
                    ci.writeByte(18, w); ci.writeByte(i32, w + 1); w += 2;
                } else {
                    ci.writeByte(19, w); ci.write16bit(i32, w + 1); w += 3;
                }
                ci.writeByte(179, w); ci.write16bit(vref, w + 1);          // putstatic lf$vDiv = 32
                ci.insertGap(entry, headLen);
                w = entry;
                if (i64 < 256) {
                    ci.writeByte(18, w); ci.writeByte(i64, w + 1); w += 2;
                } else {
                    ci.writeByte(19, w); ci.write16bit(i64, w + 1); w += 3;
                }
                ci.writeByte(179, w); ci.write16bit(vref, w + 1);          // putstatic lf$vDiv = 64
                // the inserted sequences transiently stack model+float: the six
                // instruction form already peaks at 2, but stay defensive
                if (ca.getMaxStack() < 2) {
                    ca.setMaxStack(2);
                }
                Logger.info("[skin64] fp-hand: first-person sleeve wired in " + cc.getName()
                    + " (entry @" + entry + ", shell call @" + retPos + ").");
            }
        };
    }

    /**
     * vDiv bracket for model subclasses that build their own limb boxes AFTER
     * super() returns - beta ModelSkeleton replaces all four limbs (2px boxes at
     * the classic origins, mirror flag kept). Those creations sit outside the
     * model ctor's 64/32 bracket, so with the ctor-time UV bake they divide v by
     * 32 against the upgraded 64-tall sheet: the limb bands sample the empty
     * layer rows (legs invisible, arms scrambled). Bracket each such descendant
     * ctor: vDiv=64 right after the super invokespecial, vDiv=32 before every
     * RETURN. Constructors that create no cube boxes stay byte-identical, so
     * ModelZombie (rotation-only) and unrelated subclasses are untouched.
     */
    static CtTransformer subClassSurgery(final String model, final String cube, final String face) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                String sup = cf.getSuperclass();
                if (sup == null) {
                    return;
                }
                // ConstPool.getMethodrefClassName returns DOT-separated names -
                // comparing slash forms only ever matched single-letter obf names
                // (beta); classic package-qualified models silently missed before.
                String superInt = sup;
                String cubeInt = cube;
                int vref = cp.addFieldrefInfo(cp.addClassInfo(face.replace('.', '/')), "lf$vDiv", "F");
                int i32 = cp.addFloatInfo(32.0f);
                int i64 = cp.addFloatInfo(64.0f);
                int headLen = (i64 < 256 ? 2 : 3) + 3;
                int tailLen = (i32 < 256 ? 2 : 3) + 3;
                int patched = 0;
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    if (!"<init>".equals(mi.getName())) {
                        continue;
                    }
                    CodeAttribute ca = mi.getCodeAttribute();
                    if (ca == null) {
                        continue;
                    }
                    byte[] code = ca.getCode();
                    CodeIterator ci0 = ca.iterator();
                    ArrayList starts = new ArrayList();
                    while (ci0.hasNext()) {
                        starts.add(new Integer(ci0.next()));
                    }
                    int t = 0;
                    int superPos = -1;
                    while (t < starts.size()) {
                        int p = ((Integer) starts.get(t)).intValue();
                        if ((code[p] & 0xFF) == 183) { // invokespecial
                            int idx = ((code[p + 1] & 0xFF) << 8) | (code[p + 2] & 0xFF);
                            if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                && "<init>".equals(cp.getMethodrefName(idx))
                                && superInt.equals(cp.getMethodrefClassName(idx))) {
                                superPos = p;
                                break;
                            }
                        }
                        t++;
                    }
                    if (superPos < 0) {
                        continue; // this(...) delegate
                    }
                    // cube constructions after the super call, plus the RETURNs
                    // that must restore the divisor
                    boolean creates = false;
                    ArrayList rets = new ArrayList();
                    for (; t < starts.size(); t++) {
                        int p = ((Integer) starts.get(t)).intValue();
                        int op = code[p] & 0xFF;
                        if (op == 177) {
                            rets.add(new Integer(p));
                        } else if (op == 183) {
                            int idx = ((code[p + 1] & 0xFF) << 8) | (code[p + 2] & 0xFF);
                            if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                && "<init>".equals(cp.getMethodrefName(idx))
                                && cubeInt.equals(cp.getMethodrefClassName(idx))) {
                                creates = true;
                            }
                        }
                    }
                    if (!creates || rets.size() == 0) {
                        continue;
                    }
                    CodeIterator ci = ca.iterator();
                    for (int r = rets.size() - 1; r >= 0; r--) {
                        int rp = ((Integer) rets.get(r)).intValue();
                        ci.insertGap(rp, tailLen);
                        int w = rp;
                        if (i32 < 256) {
                            ci.writeByte(18, w); ci.writeByte(i32, w + 1); w += 2;
                        } else {
                            ci.writeByte(19, w); ci.write16bit(i32, w + 1); w += 3;
                        }
                        ci.writeByte(179, w); ci.write16bit(vref, w + 1); // putstatic lf$vDiv = 32
                    }
                    ci.insertGap(superPos + 3, headLen);
                    int w = superPos + 3;
                    if (i64 < 256) {
                        ci.writeByte(18, w); ci.writeByte(i64, w + 1); w += 2;
                    } else {
                        ci.writeByte(19, w); ci.write16bit(i64, w + 1); w += 3;
                    }
                    ci.writeByte(179, w); ci.write16bit(vref, w + 1);     // putstatic lf$vDiv = 64
                    if (ca.getMaxStack() < 1) {
                        ca.setMaxStack(1);
                    }
                    patched++;
                }
                if (patched > 0) {
                    Logger.info("[skin64] sub-class: " + cc.getName() + " vDiv-bracketed "
                        + patched + " ctor(s).");
                }
            }
        };
    }

    /**
     * Swing sync: the rotation-driver method writes the base boxes' rotation
     * fields directly and copies head's into the hat; the layers get the same
     * treatment for every rotation field the driver touches (0629 b/c/d,
     * 0223 a/b/c - names discovered, not assumed).
     */
    private static String syncLayersSrc(ArrayList rots, String bodyF, String armRF, String armLF,
            String legRF, String legLF) {
        String[] bases = new String[]{bodyF, armRF, armLF, legRF, legLF};
        String[] lays = new String[]{"lf$bodyLayer", "lf$armRLayer", "lf$armLLayer", "lf$legRLayer", "lf$legLLayer"};
        StringBuffer b = new StringBuffer("public void lf$syncLayers() { ");
        for (int i = 0; i < 5; i++) {
            for (int j = 0; j < rots.size(); j++) {
                String r = (String) rots.get(j);
                b.append(lays[i]).append(".").append(r).append(" = this.").append(bases[i])
                    .append(".").append(r).append("; ");
            }
        }
        b.append("}");
        return b.toString();
    }

    private static String setLayersSrc(String showModel) {
        return "public void lf$setLayers(boolean on) { lf$bodyLayer." + showModel + " = on; "
            + "lf$armRLayer." + showModel + " = on; lf$armLLayer." + showModel + " = on; "
            + "lf$legRLayer." + showModel + " = on; lf$legLLayer." + showModel + " = on; }";
    }

    /** Position of the lf$initLayers invokevirtual in a ctor copy (-1 absent). */
    private static int initLayersSite(ConstPool cp, CodeAttribute ca) {
        CodeIterator ci = ca.iterator();
        try {
            while (ci.hasNext()) {
                int p = ci.next();
                if (ci.byteAt(p) == 182) {
                    int idx = ci.u16bitAt(p + 1);
                    if (cp.getTag(idx) == ConstPool.CONST_Methodref
                        && "lf$initLayers".equals(cp.getMethodrefName(idx))
                        && "(FI)V".equals(cp.getMethodrefType(idx))) {
                        return p;
                    }
                }
            }
        } catch (Exception e) {
            return -1;
        }
        return -1;
    }

    /**
     * texman surgery: after every ImageIO.read in the (String)I loader, call
     * SkinUtils.upgradeIfNeeded(BufferedImage,String) - whitelisted 64x32
     * sheets (char/zombie/skeleton/armor) come back as 64x64, everything else
     * passes through untouched.
     */
    static CtTransformer texmanSurgery() {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                int mref = cp.addMethodrefInfo(
                    cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils"),
                    cp.addNameAndTypeInfo("upgradeIfNeeded",
                        "(Ljava/awt/image/BufferedImage;Ljava/lang/String;)Ljava/awt/image/BufferedImage;"));
                int hooked = 0;
                ArrayList sMethods = new ArrayList(); // (String)I MethodInfo with code
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    if ("(Ljava/lang/String;)I".equals(mi.getDescriptor()) && mi.getCodeAttribute() != null) {
                        sMethods.add(mi);
                    }
                }
                for (int s = 0; s < sMethods.size(); s++) {
                    MethodInfo mi = (MethodInfo) sMethods.get(s);
                    CodeAttribute ca = mi.getCodeAttribute();
                    ArrayList sites = new ArrayList();
                    CodeIterator ci = ca.iterator();
                    while (ci.hasNext()) {
                        int p = ci.next();
                        if (ci.byteAt(p) == 184) {
                            int idx = ci.u16bitAt(p + 1);
                            if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                && "javax.imageio.ImageIO".equals(cp.getMethodrefClassName(idx))
                                && "read".equals(cp.getMethodrefName(idx))) {
                                sites.add(new Integer(p));
                            }
                        }
                    }
                    if (sites.isEmpty()) {
                        continue;
                    }
                    // path string: slot 1 for an instance method, slot 0 when static
                    int aload = (mi.getAccessFlags() & AccessFlag.STATIC) != 0 ? 42 : 43;
                    CodeIterator ci2 = ca.iterator();
                    for (int k = sites.size() - 1; k >= 0; k--) {
                        int p = ((Integer) sites.get(k)).intValue() + 3;
                        ci2.insertGap(p, 4);
                        ci2.writeByte(aload, p);
                        ci2.writeByte(184, p + 1);
                        ci2.write16bit(mref, p + 2);
                    }
                    ca.setMaxStack(ca.getMaxStack() + 1);
                    hooked += sites.size();
                }
                if (hooked == 0) {
                    // Era B/C shape: the (String)I body does not call ImageIO.read
                    // itself - it delegates to a private (InputStream)BufferedImage
                    // helper. Hook every call of that helper inside the (String)I
                    // body: dup the decoded image, upgrade it, drop the original.
                    String helper = null;
                    ms = cf.getMethods().iterator();
                    while (ms.hasNext()) {
                        MethodInfo mi = (MethodInfo) ms.next();
                        if ("(Ljava/io/InputStream;)Ljava/awt/image/BufferedImage;".equals(mi.getDescriptor())
                            && mi.getCodeAttribute() != null && bodyCallsImageIORead(mi)) {
                            helper = mi.getName();
                            break;
                        }
                    }
                    if (helper != null) {
                        for (int s = 0; s < sMethods.size(); s++) {
                            MethodInfo mi = (MethodInfo) sMethods.get(s);
                            CodeAttribute ca = mi.getCodeAttribute();
                            ArrayList sites = new ArrayList();
                            CodeIterator ci = ca.iterator();
                            while (ci.hasNext()) {
                                int p = ci.next();
                                int op = ci.byteAt(p);
                                // private helpers are invoked with invokespecial (183)
                                if (op == 182 || op == 183 || op == 184) {
                                    int idx = ci.u16bitAt(p + 1);
                                    if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                        && cf.getName().equals(cp.getMethodrefClassName(idx).replace('/', '.'))
                                        && helper.equals(cp.getMethodrefName(idx))
                                        && "(Ljava/io/InputStream;)Ljava/awt/image/BufferedImage;".equals(cp.getMethodrefType(idx))) {
                                        sites.add(new Integer(p));
                                    }
                                }
                            }
                            if (sites.isEmpty()) {
                                continue;
                            }
                            int aload = (mi.getAccessFlags() & AccessFlag.STATIC) != 0 ? 42 : 43;
                            CodeIterator ci2 = ca.iterator();
                            for (int k = sites.size() - 1; k >= 0; k--) {
                                int p = ((Integer) sites.get(k)).intValue() + 3;
                                ci2.insertGap(p, 7);
                                ci2.writeByte(89, p);          // dup the decoded image
                                ci2.writeByte(aload, p + 1);   // path string (slot 1 is never reassigned)
                                ci2.writeByte(184, p + 2);     // invokestatic upgradeIfNeeded
                                ci2.write16bit(mref, p + 3);
                                ci2.writeByte(95, p + 5);      // swap
                                ci2.writeByte(87, p + 6);      // pop the un-upgraded original
                            }
                            ca.setMaxStack(ca.getMaxStack() + 2);
                            hooked += sites.size();
                        }
                    }
                }
                Logger.info("[skin64] texman: " + hooked + " decode site(s) -> SkinUtils.upgradeIfNeeded.");
                // Dynamic upload path: the classic (BufferedImage)I loader takes
                // an already-decoded player sheet (NetworkPlayer/Player
                // newTexture) that bypasses the path whitelist entirely. Hook
                // its entry: slot-load the image, replace it with the band-
                // fixed one. Only install on an unambiguous single match.
                int fmref = cp.addMethodrefInfo(
                    cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils"),
                    cp.addNameAndTypeInfo("fixSkinBands",
                        "(Ljava/awt/image/BufferedImage;)Ljava/awt/image/BufferedImage;"));
                MethodInfo upload = null;
                int uploadN = 0;
                ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    if ("(Ljava/awt/image/BufferedImage;)I".equals(mi.getDescriptor())
                        && mi.getCodeAttribute() != null) {
                        upload = mi;
                        uploadN++;
                    }
                }
                if (uploadN == 1) {
                    CodeAttribute ca = upload.getCodeAttribute();
                    int slot = (upload.getAccessFlags() & AccessFlag.STATIC) != 0 ? 0 : 1;
                    CodeIterator ci = ca.iterator();
                    ci.insertGap(0, 6);
                    ci.writeByte(42 + slot, 0);   // aload_<slot>
                    ci.writeByte(184, 1);         // invokestatic fixSkinBands
                    ci.write16bit(fmref, 2);
                    ci.writeByte(75 + slot, 5);   // astore_<slot>
                    ca.setMaxStack(ca.getMaxStack() + 1);
                    Logger.info("[skin64] texman: upload site " + upload.getName()
                        + " -> SkinUtils.fixSkinBands.");
                } else if (uploadN > 1) {
                    Logger.info("[skin64] texman: " + uploadN
                        + " (BufferedImage)I methods, upload hook skipped (sheets rely on the path hook).");
                }
            }
        };
    }

    /** True when the method body contains an invokestatic ImageIO.read. */
    private static boolean bodyCallsImageIORead(MethodInfo mi) {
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

    /**
     * render surgery (slim route only, registered iff slimPlan passed): the
     * three "new model; <grow>; invokespecial model.&lt;init&gt;:(F)V" sites in
     * the player render ctor become calls of the parameterized (FFI)V ctor -
     * the delegation's constant 2nd float is inlined and SkinUtils.lf$slimW is
     * read as the width argument right before the invokespecial. All three
     * sites must be found or nothing is patched (a half-patched render would
     * desync body/armor widths). at/bn/ec keep calling the old ctors: 4px.
     */
    static CtTransformer renderSurgery(final String model, final String cube, final String base, final float secondFloat) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                int mref = cp.addMethodrefInfo(cp.addClassInfo(model.replace('.', '/')),
                    cp.addNameAndTypeInfo("<init>", "(FFI)V"));
                int sfref = cp.addFieldrefInfo(
                    cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils"), "lf$slimW", "I");
                // push of the inlined 2nd float: fconst when possible, else ldc_w
                byte[] fIns;
                if (secondFloat == 0.0f) {
                    fIns = new byte[]{11};
                } else if (secondFloat == 1.0f) {
                    fIns = new byte[]{12};
                } else if (secondFloat == 2.0f) {
                    fIns = new byte[]{13};
                } else {
                    int fi = cp.addFloatInfo(secondFloat);
                    fIns = new byte[]{19, (byte) (fi >> 8), (byte) fi};
                }
                int insLen = fIns.length + 3; // + getstatic lf$slimW
                int esref = cp.addMethodrefInfo(
                    cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils"),
                    cp.addNameAndTypeInfo("ensureSlim", "()V"));
                int patched = 0;
                float[] pendingGrows = null;
                String[] pendingNames = null;
                String pendingD = null, pendingE = null;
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
                    ArrayList sites = new ArrayList();
                    int firstPos = -1;
                    CodeIterator ci = ca.iterator();
                    while (ci.hasNext()) {
                        int p = ci.next();
                        if (firstPos < 0) {
                            firstPos = p;
                        }
                        if (ci.byteAt(p) == 183) {
                            int idx = ci.u16bitAt(p + 1);
                            if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                && model.equals(cp.getMethodrefClassName(idx))
                                && "<init>".equals(cp.getMethodrefName(idx))
                                && "(F)V".equals(cp.getMethodrefType(idx))) {
                                sites.add(new Integer(p));
                            }
                        }
                    }
                    if (sites.isEmpty()) {
                        continue;
                    }
                    if (sites.size() != 3) {
                        Logger.error("skin64: render " + cc.getName() + " ctor has " + sites.size()
                            + " model sites, not the 3 of the slim route - leaving alone.");
                        return;
                    }
                    CodeIterator ci2 = ca.iterator();
                    for (int k = sites.size() - 1; k >= 0; k--) {
                        int p = ((Integer) sites.get(k)).intValue();
                        ci2.insertGap(p, insLen);
                        for (int j = 0; j < fIns.length; j++) {
                            ci2.writeByte(fIns[j] & 0xFF, p + j);
                        }
                        ci2.writeByte(178, p + fIns.length);      // getstatic
                        ci2.write16bit(sfref, p + fIns.length + 1);
                        ci2.write16bit(mref, p + insLen + 1);     // shifted invokespecial operand
                    }
                    // the render is constructed before char.png ever reaches the
                    // texman hook: make the width decision at ctor entry
                    ci2.insertGap(firstPos, 3);
                    ci2.writeByte(184, firstPos);                 // invokestatic
                    ci2.write16bit(esref, firstPos + 1);
                    ca.setMaxStack(ca.getMaxStack() + 2);
                    patched += sites.size();

                    if (patched == 3) {
                        // late metadata (official skins arrive after the render
                        // was built) must rebuild e/f/g, not just set the field.
                        // Locate the rewritten (FFI)V calls directly instead of
                        // recomputing gap-shifted positions.
                        CodeIterator c3 = ca.iterator();
                        ArrayList allPos = new ArrayList();
                        ArrayList ffiIdx = new ArrayList();
                        while (c3.hasNext()) {
                            int p = c3.next();
                            allPos.add(new Integer(p));
                            if (c3.byteAt(p) == 183) {
                                int idx = c3.u16bitAt(p + 1);
                                if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                    && model.equals(cp.getMethodrefClassName(idx))
                                    && "<init>".equals(cp.getMethodrefName(idx))
                                    && "(FFI)V".equals(cp.getMethodrefType(idx))) {
                                    ffiIdx.add(new Integer(allPos.size() - 1));
                                }
                            }
                        }
                        String[] names = new String[3];
                        float[] grows = new float[3];
                        String dName = null, eName = null;
                        boolean ok = ffiIdx.size() == 3;
                        for (int k = 0; ok && k < 3; k++) {
                            int ai = ((Integer) ffiIdx.get(k)).intValue();
                            int p = ((Integer) allPos.get(ai)).intValue();
                            // before the rewritten call: grow, inlined float, getstatic
                            grows[k] = growAt(cp, c3, ((Integer) allPos.get(ai - 3)).intValue());
                            int q = p + 3;
                            int op = c3.byteAt(q);
                            if (op == 181) {
                                names[k] = cp.getFieldrefName(c3.u16bitAt(q + 1));
                            } else if (op == 18 || op == 19 || (op >= 11 && op <= 13)) {
                                // super(new model(g), y): the float push that
                                // feeds the super ctor follows; e is later
                                // assigned from the base-class field: find
                                // the "getfield; putfield" pair
                                names[k] = "";
                            } else {
                                ok = false;
                            }
                        }
                        if (names[0].equals("")) {
                            CodeIterator c4 = ca.iterator();
                            while (c4.hasNext()) {
                                int p = c4.next();
                                if (c4.byteAt(p) == 180) {
                                    int q = c4.next();
                                    if (c4.byteAt(q) == 192) {
                                        q = c4.next(); // (fb) d - checkcast
                                    }
                                    if (c4.byteAt(q) == 181) {
                                        dName = cp.getFieldrefName(c4.u16bitAt(p + 1));
                                        eName = cp.getFieldrefName(c4.u16bitAt(q + 1));
                                        break;
                                    }
                                }
                            }
                            if (dName == null) {
                                ok = false;
                            }
                        }
                        if (!ok || Float.isNaN(grows[0]) || Float.isNaN(grows[1]) || Float.isNaN(grows[2])) {
                            Logger.error("skin64: render " + cc.getName()
                                + " ctor shape lacks field anchors, no late-metadata rebuild.");
                        } else {
                            // NOT inline: addMethod would mutate the methods
                            // list we are still iterating (CME)
                            pendingGrows = grows;
                            pendingNames = names;
                            pendingD = dName;
                            pendingE = eName;
                        }
                    }
                }
                if (pendingGrows != null) {
                    installRefresh(cc, model, secondFloat, pendingGrows, pendingNames, pendingD, pendingE);
                }
                if (patched == 3) {
                    Logger.info("[skin64] render " + cc.getName()
                        + ": 3 model ctor sites -> (FFI)V w/ SkinUtils.lf$slimW.");
                }
                // A-route: the armor models are fb instances too, so they own
                // layer boxes. The armor sheets' layer bands are transparent
                // (upgrade64 only fills the left-limb rows), but hide them on
                // the worn path anyway: one dup/iconst_0/invokevirtual before
                // the per-slot model render call. The skin model's layers stay
                // occluded by the +0.5/+1.0 armor shells (depth test), so no
                // per-slot hiding is needed there.
                if (base != null) {
                    try {
                        String showModel = showModelName(
                            cc.getClassPool().get(cube).getClassFile());
                        if (showModel != null) {
                            String baseDesc = "(L" + base.replace('.', '/') + ";)V";
                            Iterator ma = cf.getMethods().iterator();
                            while (ma.hasNext()) {
                                MethodInfo mi = (MethodInfo) ma.next();
                                if (mi.getCodeAttribute() == null) {
                                    continue;
                                }
                                int hides = 0, callPos = -1;
                                CodeAttribute ca2 = mi.getCodeAttribute();
                                CodeIterator ci2 = ca2.iterator();
                                byte[] code = ca2.getCode();
                                while (ci2.hasNext()) {
                                    int p = ci2.next();
                                    int op = code[p] & 0xFF;
                                    if (op == 181) {
                                        int idx = ci2.u16bitAt(p + 1);
                                        if (cp.getTag(idx) == ConstPool.CONST_Fieldref
                                            && cube.equals(cp.getFieldrefClassName(idx).replace('/', '.'))
                                            && showModel.equals(cp.getFieldrefName(idx))
                                            && "Z".equals(cp.getFieldrefType(idx))) {
                                            hides++;
                                        }
                                    } else if (op == 182) {
                                        int idx = ci2.u16bitAt(p + 1);
                                        if (cp.getTag(idx) == ConstPool.CONST_Methodref
                                            && baseDesc.equals(cp.getMethodrefType(idx))) {
                                            callPos = p;
                                        }
                                    }
                                }
                                if (hides >= 5 && callPos > 0) {
                                    int slMref = cp.addMethodrefInfo(cp.addClassInfo(model.replace('.', '/')),
                                        cp.addNameAndTypeInfo("lf$setLayers", "(Z)V"));
                                    CodeIterator aci = ca2.iterator();
                                    aci.insertGap(callPos, 5);
                                    aci.writeByte(89, callPos);    // dup: model on TOS
                                    aci.writeByte(3, callPos + 1); // iconst_0
                                    aci.writeByte(182, callPos + 2);
                                    aci.write16bit(slMref, callPos + 3);
                                    ca2.setMaxStack(ca2.getMaxStack() + 1);
                                    Logger.info("[skin64] render " + cc.getName()
                                        + ": armor model layers hidden per frame.");
                                    break;
                                }
                            }
                        }
                    } catch (Exception e) {
                        Logger.info("[skin64] render " + cc.getName()
                            + ": armor-hide anchor missing, armor-layer bands stay transparent.");
                    }
                }
            }
        };
    }

    /** Value of a float push instruction (fconst/ldc/ldc_w), NaN otherwise. */
    private static float growAt(ConstPool cp, CodeIterator ci, int p) throws Exception {
        int op = ci.byteAt(p);
        if (op >= 11 && op <= 13) {
            return op - 11;
        }
        if (op == 18) {
            return cp.getFloatInfo(ci.signedByteAt(p + 1) & 0xFF);
        }
        if (op == 19) {
            return cp.getFloatInfo(ci.u16bitAt(p + 1));
        }
        return Float.NaN;
    }

    /**
     * Late-metadata rebuild: static lf$render/lf$lastW on the render class,
     * a lf$refresh() that re-runs the three model constructions with the new
     * width (field names and grow constants recovered from the ctor), and a
     * class-init that registers this class with SkinUtils so the proxy/texman
     * decision paths can invoke it reflectively.
     */
    private static void installRefresh(CtClass cc, String model, float secondFloat,
            float[] grows, String[] names, String dName, String eName) {
        try {
            installRefreshInner(cc, model, secondFloat, grows, names, dName, eName);
        } catch (Throwable t) {
            Logger.error("skin64: render " + cc.getName()
                + " refresh install failed, late-metadata rebuild unavailable (steve-time initial width still applies).", t);
        }
    }

    private static void installRefreshInner(CtClass cc, String model, float secondFloat,
            float[] grows, String[] names, String dName, String eName) throws Exception {
        ClassPool pool = cc.getClassPool();
        CtField lw = new CtField(CtClass.intType, "lf$lastW", cc);
        lw.setModifiers(Modifier.STATIC);
        cc.addField(lw);
        CtField rd = new CtField(pool.get("java.lang.Object"), "lf$render", cc);
        rd.setModifiers(Modifier.STATIC);
        cc.addField(rd);

        String cn = cc.getName();
        String sf = String.valueOf(secondFloat);
        StringBuffer b = new StringBuffer();
        // The (FFI)V ctor is NOT visible to this compile: the model class was
        // already detached from the pool after its own transform. Recover the
        // ctor reflectively at runtime, when the patched model is loaded.
        // Beta jars carry a top-level "uk" class: javassist's parser resolves the
        // first segment of uk.betacraft... as that class and the compile dies
        // ("no such field: uk$betacraft/..."). All SkinUtils member access in
        // compiled source therefore goes through Class.forName string literals.
        b.append("public static void lf$refresh() { Object ro = lf$render; if (ro == null) return; ")
            .append(cn).append(" r = (").append(cn).append(") ro; ")
            .append("int w; try { w = Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$slimW\").getInt(null); } catch (Exception ex) { return; } if (w == lf$lastW) return;")
            .append("java.lang.reflect.Constructor mc; java.lang.Object m0; java.lang.Object m1; java.lang.Object m2; ")
            .append("try { mc = Class.forName(\"").append(model)
            .append("\").getConstructor(new Class[]{Float.TYPE, Float.TYPE, Integer.TYPE}); ")
            .append("m0 = mc.newInstance(new Object[]{new Float(").append(String.valueOf(grows[0])).append("f), new Float(")
            .append(sf).append("f), new Integer(w)}); ")
            .append("m1 = mc.newInstance(new Object[]{new Float(").append(String.valueOf(grows[1])).append("f), new Float(")
            .append(sf).append("f), new Integer(w)}); ")
            .append("m2 = mc.newInstance(new Object[]{new Float(").append(String.valueOf(grows[2])).append("f), new Float(")
            .append(sf).append("f), new Integer(w)}); } catch (Exception e0) { return; }");
        for (int k = 0; k < 3; k++) {
            Object m = k == 0 ? (Object) "m0" : (k == 1 ? (Object) "m1" : (Object) "m2");
            if (names[k].length() == 0) {
                // the super-fed model: base-class field is protected there,
                // set it reflectively; the local e alias is this class's own
                b.append("try { java.lang.reflect.Field dfd = ").append(cn)
                    .append(".class.getSuperclass().getDeclaredField(\"").append(dName)
                    .append("\"); dfd.setAccessible(true); dfd.set(r, ").append(m).append("); } catch (Exception e1) { return; } ")
                    .append("r.").append(eName).append(" = (").append(model).append(") ").append(m).append(";");
            } else {
                b.append("r.").append(names[k]).append(" = (").append(model).append(") ").append(m).append(";");
            }
        }
        b.append(" lf$lastW = w; }");
        cc.addMethod(CtNewMethod.make(b.toString(), cc));

        CtConstructor[] cs = cc.getConstructors();
        for (int k = 0; k < cs.length; k++) {
            cs[k].insertAfter("lf$render = this; try { lf$lastW = Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$slimW\").getInt(null); } catch (Exception ex) { }");
        }
        cc.makeClassInitializer().insertAfter(
            "try { Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$renderClass\").set(null, " + cn + ".class); } catch (Exception ex) { }");
        Logger.info("[skin64] render " + cn + ": late-metadata model rebuild installed.");
    }

    // ---- classic (pre-indev) slim route ----

    /**
     * Classic model construction sites inside one code attribute:
     * "new model; [dup;] <const float grow>; invokespecial model.&lt;init&gt;:(F)V".
     * Subclass super() delegations (aload_0, no new) and runtime-grow sites
     * (fload) are not matches. Returns {invokespecialPos, putKind, growBits}
     * with putKind 1=putfield, 2=putstatic, 0=the result is not stored to a
     * field of this class (local/dead - rewritten but not refreshable).
     */
    static ArrayList classicSites(CodeAttribute ca, ConstPool cp, String model) throws Exception {
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        ArrayList out = new ArrayList();
        int m = pList.size();
        for (int k = 1; k < m; k++) {
            if (iv(oList, k) != 183) {
                continue;
            }
            int ip = iv(pList, k);
            int idx = ci.u16bitAt(ip + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !model.equals(cp.getMethodrefClassName(idx))
                || !"<init>".equals(cp.getMethodrefName(idx))
                || !"(F)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            float g = floatLoad(cp, ci, iv(oList, k - 1), iv(pList, k - 1));
            if (Float.isNaN(g)) {
                continue; // grow must be a compile-time constant
            }
            int nk = iv(oList, k - 2) == 89 ? k - 3 : k - 2; // new is 2 back, 3 behind a dup
            if (nk < 0 || iv(oList, nk) != 187) {
                continue;
            }
            if (!model.equals(cp.getClassInfo(ci.u16bitAt(iv(pList, nk) + 1)).replace('/', '.'))) {
                continue;
            }
            int put = k + 1 < m ? iv(oList, k + 1) : -1;
            int kind = put == 181 ? 1 : (put == 179 ? 2 : 0);
            out.add(new int[]{ip, kind, Float.floatToIntBits(g)});
        }
        return out;
    }

    /**
     * Classic holder surgery (registered on every class the premain scan found
     * model ctor sites in): each "new model; grow; invokespecial (F)V" becomes
     * "new model; grow; getstatic SkinUtils.lf$slimW; invokespecial (FI)V", and
     * the width decision (ensureSlim) is forced to the method entry so it
     * exists before the first model is built. Sites that store the model to a
     * field of this class additionally gain the late-metadata rebuild: static
     * lf$refresh() re-constructs those fields with the current width (the
     * classic model cache / HumanoidMob statics). Instance-snapshot holders are
     * a known limitation: freshly spawned mobs pick the new width up. Sites
     * with a non-zero constant grow (the humanoid.armor shell clone) are left
     * on the 4px (F)V ctor: the plate texture is fixed 4px art and the shell
     * rides 4px mob bodies, so it must never follow the player's slim width.
     */
    static CtTransformer classicSlimSurgery(final String model, final String cube) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                int fiMref = cp.addMethodrefInfo(cp.addClassInfo(model.replace('.', '/')),
                    cp.addNameAndTypeInfo("<init>", "(FI)V"));
                int sfref = cp.addFieldrefInfo(
                    cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils"), "lf$slimW", "I");
                int esref = cp.addMethodrefInfo(
                    cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils"),
                    cp.addNameAndTypeInfo("ensureSlim", "()V"));
                ArrayList fieldSites = new ArrayList(); // {fieldName, Boolean isStatic, Float grow}
                int patched = 0;
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    if (!mi.isConstructor() && !"<clinit>".equals(mi.getName())) {
                        continue;
                    }
                    CodeAttribute ca = mi.getCodeAttribute();
                    if (ca == null) {
                        continue;
                    }
                    ArrayList sites = classicSites(ca, cp, model);
                    if (sites.isEmpty()) {
                        continue;
                    }
                    CodeIterator ci = ca.iterator();
                    int here = 0;
                    for (int k = sites.size() - 1; k >= 0; k--) {
                        int[] s = (int[]) sites.get(k);
                        int p = s[0];
                        if (Float.intBitsToFloat(s[2]) != 0.0f) {
                            // grow != 0 = the armor shell clone (classic ModelCache
                            // builds humanoid.armor as new model(1.0F)). The plate
                            // texture is fixed 4px classic art and the shell rides
                            // 4px mob bodies - slimming the shell desyncs its arm
                            // boxes (3px + lower pivot) from the art. Keep (F)V.
                            continue;
                        }
                        ci.insertGap(p, 3);
                        ci.writeByte(178, p);      // getstatic SkinUtils.lf$slimW
                        ci.write16bit(sfref, p + 1);
                        ci.write16bit(fiMref, p + 4); // invokespecial operand, shifted +3
                        if (s[1] != 0) {
                            // the put follows the shifted invokespecial: opcode p+6, operand p+7
                            int fr = ci.u16bitAt(p + 7);
                            fieldSites.add(new Object[]{cp.getFieldrefName(fr),
                                new Boolean(s[1] == 2), new Float(Float.intBitsToFloat(s[2]))});
                        }
                        here++;
                    }
                    if (here == 0) {
                        continue;
                    }
                    // the width decision must exist BEFORE the first model is built
                    ci.insertGap(0, 3);
                    ci.writeByte(184, 0);          // invokestatic SkinUtils.ensureSlim
                    ci.write16bit(esref, 1);
                    ca.setMaxStack(ca.getMaxStack() + 1);
                    patched += here;
                }
                if (patched == 0) {
                    return;
                }
                if (!fieldSites.isEmpty()) {
                    try {
                        installClassicRefresh(cc, model, fieldSites, true);
                    } catch (Throwable t) {
                        Logger.error("skin64: classic refresh install failed in " + cc.getName()
                            + ", late-metadata rebuild unavailable (steve-time initial width still applies).", t);
                    }
                }
                Logger.info("[skin64] classic slim: " + cc.getName() + ": " + patched
                    + " model ctor site(s) -> (FI)V w/ SkinUtils.lf$slimW.");
            }
        };
    }

    /**
     * Late-metadata rebuild for a classic holder: lf$refresh() reconstructs the
     * model(s) this class stores in its fields (static or, for the model-cache
     * shape, in the single captured instance) with the current lf$slimW. The
     * (FI)V ctor is not visible to the javassist compile (the model class was
     * detached after its own transform), so the ctor is recovered reflectively
     * at runtime, exactly like the indev installRefresh does.
     */
    private static void installClassicRefresh(CtClass cc, String model, ArrayList fieldSites, boolean twoArg) throws Exception {
        boolean needHolder = false;
        for (int i = 0; i < fieldSites.size(); i++) {
            Object[] s = (Object[]) fieldSites.get(i);
            if (!((Boolean) s[1]).booleanValue()) {
                needHolder = true;
            }
        }
        ClassPool pool = cc.getClassPool();
        CtField lw = new CtField(CtClass.intType, "lf$lastW", cc);
        lw.setModifiers(Modifier.STATIC);
        cc.addField(lw);
        if (needHolder) {
            CtField hd = new CtField(pool.get("java.lang.Object"), "lf$holder", cc);
            hd.setModifiers(Modifier.STATIC);
            cc.addField(hd);
        }
        String cn = cc.getName();
        StringBuffer b = new StringBuffer();
        b.append("public static void lf$refresh() { int w; try { w = Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$slimW\").getInt(null); } catch (Exception ex) { return; } if (w == lf$lastW) return; ");
        if (needHolder) {
            b.append("Object t = lf$holder; if (t == null) { System.err.println(\"[skin64] lf$refresh: holder null\"); return; } ");
        }
        b.append("java.lang.reflect.Constructor mc; ");
        for (int i = 0; i < fieldSites.size(); i++) {
            b.append("java.lang.Object m").append(i).append("; ");
        }
        if (twoArg) {
            b.append("try { mc = Class.forName(\"").append(model)
                .append("\").getConstructor(new Class[]{Float.TYPE, Integer.TYPE}); ");
            for (int i = 0; i < fieldSites.size(); i++) {
                Object[] s = (Object[]) fieldSites.get(i);
                b.append("m").append(i).append(" = mc.newInstance(new Object[]{new Float(")
                    .append(s[2]).append("f), new Integer(w)}); ");
            }
        } else {
            b.append("try { mc = Class.forName(\"").append(model)
                .append("\").getConstructor(new Class[]{Integer.TYPE}); ");
            for (int i = 0; i < fieldSites.size(); i++) {
                b.append("m").append(i).append(" = mc.newInstance(new Object[]{new Integer(w)}); ");
            }
        }
        b.append("} catch (Exception e0) { System.err.println(\"[skin64] lf$refresh ctor failed: \" + e0); return; }");
        for (int i = 0; i < fieldSites.size(); i++) {
            Object[] s = (Object[]) fieldSites.get(i);
            b.append("try { java.lang.reflect.Field f").append(i).append(" = Class.forName(\"").append(cn)
                .append("\").getDeclaredField(\"").append(s[0])
                .append("\"); f").append(i).append(".setAccessible(true); f").append(i)
                .append(".set(").append(((Boolean) s[1]).booleanValue() ? "null" : "t")
                .append(", m").append(i).append("); } catch (Exception e1) { System.err.println(\"[skin64] lf$refresh field set failed: \" + e1); return; } ");
        }
        b.append("System.err.println(\"[skin64] lf$refresh rebuilt w=\" + w); lf$lastW = w; }");
        cc.addMethod(CtNewMethod.make(b.toString(), cc));

        if (needHolder) {
            CtConstructor[] cs = cc.getConstructors();
            for (int k = 0; k < cs.length; k++) {
                cs[k].insertAfter("lf$holder = this; try { lf$lastW = Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$slimW\").getInt(null); } catch (Exception ex) { }");
            }
        }
        cc.makeClassInitializer().insertAfter(
            "try { Class.forName(\"uk.betacraft.legacyfix.util.SkinUtils\").getField(\"lf$renderClass\").set(null, " + cn + ".class); } catch (Exception ex) { }");
        Logger.info("[skin64] classic refresh installed on " + cn + " (" + fieldSites.size()
            + " field site(s)" + (needHolder ? ", instance-cached" : ", static") + ").");
    }

    // ---- era A0 (0.0.18a .. 0.0.23a: single-layer character pipeline) ----

    /**
     * A0 addBox sites (cube.a(FFFIII)V, no grow arg) carrying arm geometry:
     * depth iconst_4, height bipush 12, width iconst_4 (or iload_1 in the
     * slim copy), dy=dz=-2.0f, dx in {-3,-1,-2}. Legs use dy=0, body/head
     * differ in width/height, so exactly the two arms match.
     */
    static ArrayList a0ArmWidthSites(ConstPool cp, CodeAttribute ca, String cubeDotted) throws Exception {
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        ArrayList out = new ArrayList();
        int m = pList.size();
        for (int k = 6; k < m; k++) {
            if (((Integer) oList.get(k)).intValue() != 182) {
                continue;
            }
            int idx = ci.u16bitAt(((Integer) pList.get(k)).intValue() + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !cubeDotted.equals(cp.getMethodrefClassName(idx))
                || !"(FFFIII)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            if (((Integer) oList.get(k - 1)).intValue() != 7) { // iconst_4 depth
                continue;
            }
            if (((Integer) oList.get(k - 2)).intValue() != 16) { // bipush
                continue;
            }
            if (ci.signedByteAt(((Integer) pList.get(k - 2)).intValue() + 1) != 12) { // height 12
                continue;
            }
            int wop = ((Integer) oList.get(k - 3)).intValue();
            if (wop != 7 && wop != 27) { // iconst_4 (original) or iload_1 (slim copy)
                continue;
            }
            float dz = ldcFloat(cp, ci, ((Integer) oList.get(k - 4)).intValue(),
                ((Integer) pList.get(k - 4)).intValue());
            float dy = ldcFloat(cp, ci, ((Integer) oList.get(k - 5)).intValue(),
                ((Integer) pList.get(k - 5)).intValue());
            int dxop = ((Integer) oList.get(k - 6)).intValue();
            float dx = ldcFloat(cp, ci, dxop, ((Integer) pList.get(k - 6)).intValue());
            // armR dx may already be the width expression (ldc 1.0f; iload_1; i2f; fsub)
            boolean dxExpr = dxop == 102 && k >= 9
                && ((Integer) oList.get(k - 7)).intValue() == 134
                && ((Integer) oList.get(k - 8)).intValue() == 27
                && ldcFloat(cp, ci, ((Integer) oList.get(k - 9)).intValue(),
                    ((Integer) pList.get(k - 9)).intValue()) == 1.0f;
            if (dy == -2.0f && dz == -2.0f && (dxExpr || dx == -3.0f || dx == -1.0f || dx == -2.0f)) {
                out.add(pList.get(k - 3));
            }
        }
        return out;
    }

    /** The armR box's dx float-load position (value -3.0f) among a(FFFIII) sites; -1 absent. */
    private static int a0ArmRightDxSite(ConstPool cp, CodeAttribute ca, String cubeDotted) throws Exception {
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        int m = pList.size();
        for (int k = 6; k < m; k++) {
            if (((Integer) oList.get(k)).intValue() != 182) {
                continue;
            }
            int idx = ci.u16bitAt(((Integer) pList.get(k)).intValue() + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !cubeDotted.equals(cp.getMethodrefClassName(idx))
                || !"(FFFIII)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            if (((Integer) oList.get(k - 1)).intValue() != 7
                || ((Integer) oList.get(k - 2)).intValue() != 16
                || ci.signedByteAt(((Integer) pList.get(k - 2)).intValue() + 1) != 12) {
                continue;
            }
            int wop = ((Integer) oList.get(k - 3)).intValue();
            if (wop != 7 && wop != 27) {
                continue;
            }
            float dz = ldcFloat(cp, ci, ((Integer) oList.get(k - 4)).intValue(),
                ((Integer) pList.get(k - 4)).intValue());
            float dy = ldcFloat(cp, ci, ((Integer) oList.get(k - 5)).intValue(),
                ((Integer) pList.get(k - 5)).intValue());
            float dx = ldcFloat(cp, ci, ((Integer) oList.get(k - 6)).intValue(),
                ((Integer) pList.get(k - 6)).intValue());
            if (dy == -2.0f && dz == -2.0f && dx == -3.0f) {
                return ((Integer) pList.get(k - 6)).intValue();
            }
        }
        return -1;
    }

    /**
     * A0 cube surgery: the UV division lives inside the cube's own display-list
     * bake (ldc 64.0f fdiv for u, ldc 32.0f fdiv for v). The character pipeline
     * only ever feeds it skin sheets, and the texman whitelist upgrade guarantees
     * every sheet is 64 tall, so the v divisor is rewritten 32.0f -> 64.0f
     * globally in this class. The list bakes on first render, after texman load.
     */
    static CtTransformer a0CubeSurgery() {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                int idx64 = findFloat(cp, 64.0f);
                if (idx64 < 0) {
                    Logger.error("skin64: A0 cube carries no 64.0f constant - jar differs, leaving it alone.");
                    return;
                }
                int patched = 0;
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    CodeAttribute ca = ((MethodInfo) ms.next()).getCodeAttribute();
                    if (ca != null) {
                        patched += replaceVDiv64(ca, cp, idx64);
                    }
                }
                if (patched == 0) {
                    Logger.error("skin64: A0 cube has no 32.0f-fdiv site - jar differs, leaving it alone.");
                    return;
                }
                Logger.info("[skin64] A0 cube: " + patched + " v-divisor site(s) 32.0f -> 64.0f.");
            }
        };
    }

    /** ldc/ldc_w of float 32.0f immediately followed by fdiv -> the 64.0f constant. */
    private static int replaceVDiv64(CodeAttribute ca, ConstPool cp, int idx64) throws Exception {
        ArrayList sites = new ArrayList(); // {pos, len}
        CodeIterator ci = ca.iterator();
        int prev = -1, prevLen = 0;
        while (ci.hasNext()) {
            int p = ci.next();
            int op = ci.byteAt(p);
            if (op == 110 && prev >= 0) {
                sites.add(new int[]{prev, prevLen});
            }
            int idx = -1, len = 0;
            if (op == 18) {
                idx = ci.signedByteAt(p + 1) & 0xFF;
                len = 2;
            } else if (op == 19) {
                idx = ci.u16bitAt(p + 1);
                len = 3;
            }
            if (idx >= 0 && cp.getTag(idx) == ConstPool.CONST_Float && cp.getFloatInfo(idx) == 32.0f) {
                prev = p;
                prevLen = len;
            } else {
                prev = -1;
            }
        }
        CodeIterator ci2 = ca.iterator();
        for (int k = sites.size() - 1; k >= 0; k--) {
            int[] s = (int[]) sites.get(k);
            int p = s[0];
            if (idx64 > 255) {
                if (s[1] == 2) {
                    ci2.insertGap(p + 2, 1); // ldc -> ldc_w
                }
                ci2.writeByte(19, p);
                ci2.write16bit(idx64, p + 1);
            } else if (s[1] == 3) {
                ci2.write16bit(idx64, p + 1); // stay ldc_w
            } else {
                ci2.writeByte(idx64, p + 1); // stay ldc
            }
        }
        return sites.size();
    }

    /**
     * A0 model surgery: the two left boxes (armL 40,16 / legL 0,16) move to the
     * 1.8 lower-half band (32,48)/(16,48). A0 cubes carry no mirror flag, so the
     * left boxes are keyed on the pivot sign: +5/2/0 (arm) and +2/12/0 (leg),
     * each verified to belong to the same box via the putfield/getfield pair
     * between the (II)V origin ctor and the (FFF)V pivot call. With slim armed
     * the surgical ()V ctor is additionally copied to a public (I)V whose arm
     * boxes take the width from slot 1 (iload_1); the original keeps iconst_4,
     * so the zombie static model stays 4px.
     */
    static CtTransformer a0ModelSurgery(final String cube, final int slim) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                MethodInfo ctor = null;
                Iterator ms = cf.getMethods().iterator();
                while (ms.hasNext()) {
                    MethodInfo mi = (MethodInfo) ms.next();
                    if (mi.isConstructor() && mi.getCodeAttribute() != null
                        && Skin64Addon.countBoxInits(cp, mi.getCodeAttribute(), cube) == 6) {
                        ctor = mi;
                        break;
                    }
                }
                if (ctor == null) {
                    Logger.error("skin64: A0: no 6-box ctor in " + cc.getName() + " - jar differs, leaving it alone.");
                    return;
                }
                int moved = moveA0LeftOrigins(cp, ctor, cube);
                if (moved != 2) {
                    Logger.error("skin64: A0: left-box pivot anchors " + moved + " != 2 in " + cc.getName()
                        + ", leaving the class alone (64x32 layout preserved).");
                    return;
                }
                if (slim != 0) {
                    MethodInfo nmi = new MethodInfo(cp, "<init>", ctor, null);
                    nmi.setDescriptor("(I)V");
                    nmi.setAccessFlags(AccessFlag.PUBLIC);
                    cf.addMethod(nmi);
                    CodeAttribute nca = nmi.getCodeAttribute();
                    nca.setMaxLocals(2); // this=0, I=1
                    ArrayList w = a0ArmWidthSites(cp, nca, cube);
                    if (w.size() == 2) {
                        CodeIterator nci = nca.iterator();
                        nci.writeByte(27, ((Integer) w.get(0)).intValue()); // iconst_4 -> iload_1
                        nci.writeByte(27, ((Integer) w.get(1)).intValue());
                        int dxp = a0ArmRightDxSite(cp, nca, cube);
                        if (dxp >= 0) {
                            int idx1 = findFloat(cp, 1.0f);
                            int op = nca.getCode()[dxp] & 0xFF;
                            int oldLen = op == 18 ? 2 : 3;
                            byte[] ins = new byte[]{19, (byte) (idx1 >> 8), (byte) idx1,
                                (byte) 27, (byte) 134, (byte) 102}; // ldc_w 1.0f; iload_1; i2f; fsub
                            if (ins.length != oldLen) {
                                nci.insertGap(dxp, ins.length - oldLen);
                            }
                            for (int j = 0; j < ins.length; j++) {
                                nci.writeByte(ins[j] & 0xFF, dxp + j);
                            }
                        } else {
                            Logger.error("skin64: A0 armR dx anchor missing in " + cc.getName()
                                + ", slim arms keep the steve inner edge (1px body gap).");
                        }
                        Logger.info("[skin64] A0 model " + cc.getName() + ": (I)V added, arm width -> slot 1, armR dx -> 1-w.");
                        ArrayList rots = armRotYLoads(cp, nca, cube);
                        if (rots.size() == 2) {
                            int idx4 = findFloat(cp, 4.0f);
                            int idx05 = findFloat(cp, 0.5f);
                            byte[] ins = new byte[]{19, (byte) (idx4 >> 8), (byte) idx4,
                                19, (byte) (idx05 >> 8), (byte) idx05,
                                (byte) 27, (byte) 134, (byte) 106, (byte) 102}; // ldc_w 4.0f; ldc_w 0.5f; iload_1; i2f; fmul; fsub
                            CodeIterator rci = nca.iterator();
                            for (int t = rots.size() - 1; t >= 0; t--) {
                                int p = ((Integer) rots.get(t)).intValue();
                                int oldOp = nca.getCode()[p] & 0xFF;
                                int oldLen = oldOp == 13 ? 1 : (oldOp == 18 ? 2 : 3);
                                if (ins.length != oldLen) {
                                    rci.insertGap(p, ins.length - oldLen);
                                }
                                for (int j = 0; j < ins.length; j++) {
                                    rci.writeByte(ins[j] & 0xFF, p + j);
                                }
                            }
                            Logger.info("[skin64] A0 model " + cc.getName() + ": arm pivots y -> 4-0.5w (steve 2.0 / slim 2.5).");
                        } else {
                            Logger.info("[skin64] A0 model " + cc.getName() + ": arm pivot shape " + rots.size()
                                + " != 2, keeping steve shoulder height.");
                        }
                        nca.setMaxStack(nca.getMaxStack() + 2);
                    } else {
                        Logger.error("skin64: A0 slim arm anchors moved in " + cc.getName()
                            + " (" + w.size() + " found), the (I)V copy keeps 4px width.");
                    }
                }
            }
        };
    }

    /**
     * Move the two left-box UV origins to (32,48)/(16,48), keyed on the pivot
     * sign. Returns the number of boxes moved (expected 2).
     */
    private static int moveA0LeftOrigins(ConstPool cp, MethodInfo ctor, String cube) throws Exception {
        CodeAttribute ca = ctor.getCodeAttribute();
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        int m = pList.size();
        ArrayList moves = new ArrayList(); // {uPos, uLen, newU, vPos, newV}
        for (int k = 7; k < m; k++) {
            if (((Integer) oList.get(k)).intValue() != 183) { // invokespecial
                continue;
            }
            int idx = ci.u16bitAt(((Integer) pList.get(k)).intValue() + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !cube.equals(cp.getMethodrefClassName(idx))
                || !"<init>".equals(cp.getMethodrefName(idx))
                || !"(II)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            // origin pushes: k-2 (u), k-1 (v); then putfield, and later the
            // pivot call (after the addBox sequence) with a matching getfield
            if (k + 1 >= m || iv(oList, k + 1) != 181) { // putfield
                continue;
            }
            int pf = ci.u16bitAt(iv(pList, k + 1) + 1);
            int pk = -1;
            for (int j = k + 2; j < m && j <= k + 20; j++) {
                if (iv(oList, j) != 182) {
                    continue;
                }
                int pidx = ci.u16bitAt(iv(pList, j) + 1);
                if (cp.getTag(pidx) != ConstPool.CONST_Methodref
                    || !cube.equals(cp.getMethodrefClassName(pidx))
                    || !"(FFF)V".equals(cp.getMethodrefType(pidx))) {
                    continue;
                }
                if (j < 4 || iv(oList, j - 4) != 180) { // getfield before x,y,z
                    continue;
                }
                int gf = ci.u16bitAt(iv(pList, j - 4) + 1);
                if (!cp.getFieldrefName(pf).equals(cp.getFieldrefName(gf))) {
                    continue;
                }
                pk = j;
                break;
            }
            if (pk < 0) {
                continue;
            }
            float x = floatLoad(cp, ci, iv(oList, pk - 3), iv(pList, pk - 3));
            float y = floatLoad(cp, ci, iv(oList, pk - 2), iv(pList, pk - 2));
            float z = floatLoad(cp, ci, iv(oList, pk - 1), iv(pList, pk - 1));
            if (z != 0.0f) {
                continue;
            }
            int uPos = iv(pList, k - 2), uOp = iv(oList, k - 2);
            int vPos = iv(pList, k - 1);
            if (x == 5.0f && y == 2.0f) {
                moves.add(new int[]{uPos, uOp == 2 ? 2 : 1, 32, vPos, 48}); // armL -> 32,48
            } else if (x == 2.0f && y == 12.0f) {
                moves.add(new int[]{uPos, uOp == 2 ? 2 : 1, 16, vPos, 48}); // legL -> 16,48
            }
        }
        if (moves.isEmpty()) {
            return 0;
        }
        CodeIterator ci2 = ca.iterator();
        for (int t = moves.size() - 1; t >= 0; t--) { // descending: gaps stay behind
            int[] mv = (int[]) moves.get(t);
            ci2.writeByte(16, mv[3]);                   // v push -> bipush
            ci2.writeByte(mv[4], mv[3] + 1);
            if (mv[1] == 2) {
                ci2.writeByte(16, mv[0]);               // u push already bipush
                ci2.writeByte(mv[2], mv[0] + 1);
            } else {
                ci2.insertGap(mv[0] + 1, 1);            // iconst -> bipush: grow by 1
                ci2.writeByte(16, mv[0]);
                ci2.writeByte(mv[2], mv[0] + 1);
            }
        }
        return moves.size();
    }

    /**
     * A0 holder surgery (registered on the applet class the premain scan pinned):
     * the player model site "new model; dup; invokespecial model.&lt;init&gt;:()V"
     * gains getstatic SkinUtils.lf$slimW and retargets to the (I)V copy, with
     * ensureSlim forced to the ctor entry. Ctor sites only: the Zombie
     * &lt;clinit&gt; static model keeps the old ()V path and stays 4px by design.
     * The putfield'd model (applet singleton) gains the late-metadata rebuild.
     */
    static CtTransformer a0HolderSurgery(final String model) {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                ClassFile cf = cc.getClassFile();
                ConstPool cp = cf.getConstPool();
                int iMref = cp.addMethodrefInfo(cp.addClassInfo(model.replace('.', '/')),
                    cp.addNameAndTypeInfo("<init>", "(I)V"));
                int sfref = cp.addFieldrefInfo(
                    cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils"), "lf$slimW", "I");
                int esref = cp.addMethodrefInfo(
                    cp.addClassInfo("uk/betacraft/legacyfix/util/SkinUtils"),
                    cp.addNameAndTypeInfo("ensureSlim", "()V"));
                ArrayList fieldSites = new ArrayList();
                int patched = 0;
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
                    ArrayList sites = a0Sites(ca, cp, model);
                    if (sites.isEmpty()) {
                        continue;
                    }
                    CodeIterator ci = ca.iterator();
                    for (int k = sites.size() - 1; k >= 0; k--) {
                        int[] s = (int[]) sites.get(k);
                        int p = s[0];
                        ci.insertGap(p, 3);
                        ci.writeByte(178, p);      // getstatic SkinUtils.lf$slimW
                        ci.write16bit(sfref, p + 1);
                        ci.write16bit(iMref, p + 4); // invokespecial operand, shifted +3
                        if (s[1] == 1) {
                            int fr = ci.u16bitAt(p + 7);
                            fieldSites.add(new Object[]{cp.getFieldrefName(fr), Boolean.FALSE, null});
                        }
                    }
                    ci.insertGap(0, 3);
                    ci.writeByte(184, 0);          // invokestatic SkinUtils.ensureSlim
                    ci.write16bit(esref, 1);
                    ca.setMaxStack(ca.getMaxStack() + 1);
                    patched += sites.size();
                }
                if (patched == 0) {
                    return;
                }
                if (!fieldSites.isEmpty()) {
                    try {
                        installClassicRefresh(cc, model, fieldSites, false);
                    } catch (Throwable t) {
                        Logger.error("skin64: A0 refresh install failed in " + cc.getName()
                            + ", late-metadata rebuild unavailable (steve-time initial width still applies).", t);
                    }
                }
                Logger.info("[skin64] A0 slim: " + cc.getName() + ": " + patched
                    + " model ctor site(s) -> (I)V w/ SkinUtils.lf$slimW.");
            }
        };
    }

    /** A0 model ctor sites in one code attribute: new model; dup; invokespecial model.<init>:()V. */
    static ArrayList a0Sites(CodeAttribute ca, ConstPool cp, String model) throws Exception {
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        ArrayList out = new ArrayList();
        int m = pList.size();
        for (int k = 2; k < m; k++) {
            if (iv(oList, k) != 183) {
                continue;
            }
            int ip = iv(pList, k);
            int idx = ci.u16bitAt(ip + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !model.equals(cp.getMethodrefClassName(idx))
                || !"<init>".equals(cp.getMethodrefName(idx))
                || !"()V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            if (iv(oList, k - 1) != 89 || iv(oList, k - 2) != 187) { // dup, new
                continue;
            }
            if (!model.equals(cp.getClassInfo(ci.u16bitAt(iv(pList, k - 2) + 1)).replace('/', '.'))) {
                continue;
            }
            int put = k + 1 < m ? iv(oList, k + 1) : -1;
            out.add(new int[]{ip, put == 181 ? 1 : (put == 179 ? 2 : 0)});
        }
        return out;
    }

    // ---- slim route anchors ----

    /**
     * The two arm boxes of the 7-box ctor: a(FFFIIIF) calls whose int args are
     * (iconst_4, bipush 12, iconst_4) with grow=fload_1 and float args
     * (dx, -2.0f, -2.0f), dx in {-3.0f, -1.0f} - the mirror box sits one pixel
     * closer to center. Legs share the int shape but load dy=0 as fconst_0, so
     * the float anchor separates them. Returns the width-load positions.
     */
    static ArrayList armWidthSites(ConstPool cp, CodeAttribute ca, String cubeDotted) throws Exception {
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        ArrayList out = new ArrayList();
        int m = pList.size();
        for (int k = 7; k < m; k++) {
            if (((Integer) oList.get(k)).intValue() != 182) { // invokevirtual
                continue;
            }
            int idx = ci.u16bitAt(((Integer) pList.get(k)).intValue() + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !cubeDotted.equals(cp.getMethodrefClassName(idx))
                || !"(FFFIIIF)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            if (((Integer) oList.get(k - 1)).intValue() != 35) { // fload_1 grow
                continue;
            }
            if (((Integer) oList.get(k - 2)).intValue() != 7) { // iconst_4 depth
                continue;
            }
            if (((Integer) oList.get(k - 3)).intValue() != 16) { // bipush
                continue;
            }
            if (ci.signedByteAt(((Integer) pList.get(k - 3)).intValue() + 1) != 12) { // height 12
                continue;
            }
            int wop = ((Integer) oList.get(k - 4)).intValue();
            if (wop != 7 && wop != 29 && wop != 28) { // width: iconst_4 (7, original), iload_3 (29, indev copy) or iload_2 (28, classic copy)
                continue;
            }
            float dz = ldcFloat(cp, ci, ((Integer) oList.get(k - 5)).intValue(),
                ((Integer) pList.get(k - 5)).intValue());
            float dy = ldcFloat(cp, ci, ((Integer) oList.get(k - 6)).intValue(),
                ((Integer) pList.get(k - 6)).intValue());
            int dxop = ((Integer) oList.get(k - 7)).intValue();
            float dx = ldcFloat(cp, ci, dxop, ((Integer) pList.get(k - 7)).intValue());
            // armR dx may already be the width expression (ldc 1.0f; iload; i2f; fsub)
            boolean dxExpr = dxop == 102 && k >= 10
                && ((Integer) oList.get(k - 8)).intValue() == 134
                && (((Integer) oList.get(k - 9)).intValue() == 29 || ((Integer) oList.get(k - 9)).intValue() == 28)
                && ldcFloat(cp, ci, ((Integer) oList.get(k - 10)).intValue(),
                    ((Integer) pList.get(k - 10)).intValue()) == 1.0f;
            if (dy == -2.0f && dz == -2.0f && (dxExpr || dx == -3.0f || dx == -1.0f || dx == -2.0f)) {
                out.add(pList.get(k - 4));
            }
        }
        return out;
    }

    /**
     * The armR box's dx float-load instruction position (value -3.0f) among
     * the a(FFFIIIF) sites; -1 when absent. Same anchor shape as
     * armWidthSites, keyed on dx == -3.0f (armL is -1.0f).
     */
    private static int armRightDxSite(ConstPool cp, CodeAttribute ca, String cubeDotted) throws Exception {
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        int m = pList.size();
        for (int k = 7; k < m; k++) {
            if (((Integer) oList.get(k)).intValue() != 182) {
                continue;
            }
            int idx = ci.u16bitAt(((Integer) pList.get(k)).intValue() + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !cubeDotted.equals(cp.getMethodrefClassName(idx))
                || !"(FFFIIIF)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            if (((Integer) oList.get(k - 1)).intValue() != 35
                || ((Integer) oList.get(k - 2)).intValue() != 7
                || ((Integer) oList.get(k - 3)).intValue() != 16
                || ci.signedByteAt(((Integer) pList.get(k - 3)).intValue() + 1) != 12) {
                continue;
            }
            int wop = ((Integer) oList.get(k - 4)).intValue();
            if (wop != 7 && wop != 29 && wop != 28) {
                continue;
            }
            float dz = ldcFloat(cp, ci, ((Integer) oList.get(k - 5)).intValue(),
                ((Integer) pList.get(k - 5)).intValue());
            float dy = ldcFloat(cp, ci, ((Integer) oList.get(k - 6)).intValue(),
                ((Integer) pList.get(k - 6)).intValue());
            float dx = ldcFloat(cp, ci, ((Integer) oList.get(k - 7)).intValue(),
                ((Integer) pList.get(k - 7)).intValue());
            if (dy == -2.0f && dz == -2.0f && dx == -3.0f) {
                return ((Integer) pList.get(k - 7)).intValue();
            }
        }
        return -1;
    }

    /**
     * The y-float-load positions of the two arm pivot calls a(FFF)V with
     * args (+-5.0f, 2.0f, 0.0f) - the classic shoulder pivots. Legs use
     * y=12, head/body y differ, so the triple is unique to the arm pair.
     */
    static ArrayList armRotYLoads(ConstPool cp, CodeAttribute ca, String cubeDotted) throws Exception {
        CodeIterator ci = ca.iterator();
        ArrayList pList = new ArrayList();
        ArrayList oList = new ArrayList();
        while (ci.hasNext()) {
            int p = ci.next();
            pList.add(new Integer(p));
            oList.add(new Integer(ci.byteAt(p)));
        }
        ArrayList out = new ArrayList();
        int m = pList.size();
        for (int k = 3; k < m; k++) {
            if (((Integer) oList.get(k)).intValue() != 182) {
                continue;
            }
            int idx = ci.u16bitAt(((Integer) pList.get(k)).intValue() + 1);
            if (cp.getTag(idx) != ConstPool.CONST_Methodref
                || !cubeDotted.equals(cp.getMethodrefClassName(idx))
                || !"(FFF)V".equals(cp.getMethodrefType(idx))) {
                continue;
            }
            float z = floatLoad(cp, ci, ((Integer) oList.get(k - 1)).intValue(),
                ((Integer) pList.get(k - 1)).intValue());
            if (z != 0.0f) {
                continue;
            }
            int opY = ((Integer) oList.get(k - 2)).intValue();
            if (opY == 13 || opY == 18 || opY == 19) {
                // classic shape: y is a plain 2.0f load right before the call
                float y = floatLoad(cp, ci, opY, ((Integer) pList.get(k - 2)).intValue());
                float x = floatLoad(cp, ci, ((Integer) oList.get(k - 3)).intValue(),
                    ((Integer) pList.get(k - 3)).intValue());
                if (y == 2.0f && (x == -5.0f || x == 5.0f)) {
                    out.add(pList.get(k - 2));
                }
            } else if (opY == 98 && k >= 5) {
                // later builds: y = fconst_2 + fload_N (caller offset), the
                // 2.0f base sits four slots back; rewriting the base keeps
                // the caller's offset intact
                int opF = ((Integer) oList.get(k - 3)).intValue();
                if (opF < 34 || opF > 37 || ((Integer) oList.get(k - 4)).intValue() != 13) {
                    continue;
                }
                float x = floatLoad(cp, ci, ((Integer) oList.get(k - 5)).intValue(),
                    ((Integer) pList.get(k - 5)).intValue());
                if (x == -5.0f || x == 5.0f) {
                    out.add(pList.get(k - 4));
                }
            }
        }
        return out;
    }

    /** Value of any float push: fconst_0/1/2 or ldc/ldc_w Float; NaN otherwise. */
    private static float floatLoad(ConstPool cp, CodeIterator ci, int op, int p) throws Exception {
        if (op >= 11 && op <= 13) {
            return op - 11;
        }
        return ldcFloat(cp, ci, op, p);
    }

    /** ConstPool index for a float constant, reused or appended. */
    private static int findFloat(ConstPool cp, float v) {
        int n = cp.getSize();
        for (int i = 1; i < n; i++) {
            try {
                if (cp.getTag(i) == ConstPool.CONST_Float && cp.getFloatInfo(i) == v) {
                    return i;
                }
            } catch (Exception e) {
                // out-of-range or non-Float tag noise: keep scanning
            }
        }
        return cp.addFloatInfo(v);
    }

    /** Value of an ldc/ldc_w float load, NaN when the instruction is not one. */
    static float ldcFloat(ConstPool cp, CodeIterator ci, int op, int p) throws Exception {
        int idx = -1;
        if (op == 18) {
            idx = ci.signedByteAt(p + 1) & 0xFF;
        } else if (op == 19) {
            idx = ci.u16bitAt(p + 1);
        }
        if (idx >= 0 && cp.getTag(idx) == ConstPool.CONST_Float) {
            return cp.getFloatInfo(idx);
        }
        return Float.NaN;
    }

    private static boolean isIntLoad(int op) {
        return op == 16 || (op >= 3 && op <= 8);
    }

    private static int intLoadValue(CodeIterator ci, int op, int pos) throws Exception {
        return op == 16 ? ci.signedByteAt(pos + 1) : op - 3;
    }

    /** Replace the converter with a pass-through: the proxy already delivers
     *  the exact sheet the patched model samples (64x64, rotated bottoms). */
    static CtTransformer converterSurgery() {
        return new CtTransformer() {
            public void transform(CtClass cc) throws Exception {
                CtMethod[] ms = cc.getDeclaredMethods();
                for (int i = 0; i < ms.length; i++) {
                    if ("(Ljava/awt/image/BufferedImage;)Ljava/awt/image/BufferedImage;".equals(ms[i].getSignature())
                        && java.lang.reflect.Modifier.isPublic(ms[i].getModifiers())) {
                        ms[i].setBody("return $1;");
                        Logger.info("[skin64] " + cc.getName() + "." + ms[i].getName() + "(BufferedImage) -> pass-through.");
                    }
                }
            }
        };
    }
}
