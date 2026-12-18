package uk.betacraft.legacyfix.util;

import uk.betacraft.legacyfix.Agent;
import uk.betacraft.legacyfix.Logger;
import uk.betacraft.legacyfix.proxy.api.MinecraftApi;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;

public class SkinUtils {
    public static final boolean OVERLAY_OUTER_HEAD_LAYER = Agent.getBooleanSetting("lf.proxy.overlayOuterHeadLayer", false);
    public static final boolean OVERLAY_OUTER_BODY_TO_BASE = Agent.getBooleanSetting("lf.proxy.overlayOuterBodyToBase", false);
    public static final boolean ROTATE_BOTTOM_TEXTURES = Agent.getBooleanSetting("lf.proxy.rotateBottomTextures", false);
    public static final boolean CONVERT_ALEX_TO_STEVE = Agent.getBooleanSetting("lf.proxy.convertAlexToSteve", false);
    public static final boolean SERVE_AS_64x32 = Agent.getBooleanSetting("lf.proxy.serveAs64x32", false);
    // set by the skin64 addon once the model/UV surgery is armed for this client
    public static final boolean SKIN64_ACTIVE = Agent.getBooleanSetting("lf.skin64.active", false);
    // Fallback only: the skin64 surgery brackets the layer render lines with a
    // real GL_ALPHA_TEST for every era-A jar whose five layer boxes are armed
    // (lf.skin64.alphaTest), so transparent shell pixels are discarded and
    // unpainted bands never render black. The bracket enables 3008 (GL_ALPHA_TEST);
    // the earlier classic-black reading was a byte-code typo (3024 = GL_DITHER),
    // now fixed and live-verified on c0.30. Where that bracket is NOT armed
    // (unknown/repak jars that fail the layersPlan pre-check), the pipeline has
    // no alpha test and a shell sampling an empty 1.8 band would write RGB=0
    // (black); the per-pixel base-band fill below is the texture-side workaround
    // for that case. Era C (b1.8+) overlays run a native alpha test.
    public static final boolean FILL_EMPTY_LAYERS = SKIN64_ACTIVE
        && !Agent.getBooleanSetting("lf.skin64.modern", false)
        && !Agent.getBooleanSetting("lf.skin64.alphaTest", false);
    // Player-model arm width (3=slim, 4=steve) fed as a constructor argument by the
    // skin64-armed player model ctor ONLY. The width is absorbed into the model
    // instance at construction; zombie/skeleton/preview models never read this field.
    // updateModelType is the single writer.
    public static int lf$slimW = 4;
    // set by the armed player render's static init: the class holding the
    // static lf$refresh() that rebuilds its model fields when lf$slimW
    // changes AFTER the render instance was constructed (late official skin
    // metadata / texman re-detection).
    public static Class lf$renderClass;

    /** Rebuild the live player models if the width decision arrived late. */
    public static void requestModelRefresh() {
        try {
            if (lf$renderClass != null) {
                lf$renderClass.getMethod("lf$refresh").invoke(null);
            }
        } catch (Throwable t) {
            Logger.error("requestModelRefresh", t);
        }
    }

    // true once the width was decided by any route; the render ctor calls
    // ensureSlim() so the decision exists BEFORE the first model is built
    // (the player render is constructed before char.png ever reaches the
    // texman hook, and the width is absorbed into instance geometry).
    private static boolean slimDecided = false;
    // true once the proxy path has decided (raw skin bytes + optional profile
    // metadata). The texman pixel hook must never override that decision: it
    // also fires for the default jar char.png (always steve) and for sheets
    // the proxy already normalized to 64x64, where forceOpaque makes the
    // slim cols 54..56 opaque and the alpha probe misreads them as classic.
    private static boolean proxyDecided = false;

    /**
     * Idempotent first-decision probe: reads /char.png straight off the game
     * classpath and runs the alpha detection. Called from the armed render
     * ctor; later proxy/texman updates override it (they are closer to the
     * authoritative skin source).
     */
    public static void ensureSlim() {
        if (slimDecided) {
            return;
        }
        try {
            InputStream in = ClassLoader.getSystemResourceAsStream("char.png");
            if (in == null) {
                return;
            }
            try {
                javax.imageio.ImageIO.setUseCache(false);
                BufferedImage img = javax.imageio.ImageIO.read(in);
                lf$slimW = detectSlim(img) ? 3 : 4;
            } finally {
                in.close();
            }
            slimDecided = true;
        } catch (Throwable t) {
            Logger.error("ensureSlim", t);
        }
    }

    public static boolean requiresFixing() {
        return OVERLAY_OUTER_BODY_TO_BASE || OVERLAY_OUTER_HEAD_LAYER || ROTATE_BOTTOM_TEXTURES || CONVERT_ALEX_TO_STEVE || SERVE_AS_64x32;
    }

    public static byte[] getFixedCape(MinecraftApi.SkinData skinData) {
        if (skinData == null) {
            return null;
        }

        try {
            if (skinData.cape != null) {
                ByteArrayInputStream bis = new ByteArrayInputStream(skinData.cape);

                ImageUtils img = new ImageUtils(bis);
                return img.crop(0, 0, 64, 32).getInByteForm();
            }
        } catch (Throwable t) {
            Logger.error("getFixedCape", t);
        }
        return null;
    }

    public static byte[] getFixedSkin(MinecraftApi.SkinData skinData) {
        if (skinData == null) {
            return null;
        }

        try {
            if (skinData.skin != null) {
                updateModelType(skinData);
                ByteArrayInputStream bis = new ByteArrayInputStream(skinData.skin);
                ImageUtils img = new ImageUtils(bis);

                // classic before 0.24
                if (OVERLAY_OUTER_HEAD_LAYER) {
                    img = overlayHeadLayer(img);
                }

                // skin64: the patched client re-UVs the left limbs to rows 48-64
                // with /64 v-divisors, so sheets must be delivered as 64x64.
                // Bottom-face rotation keeps running (the client convention for
                // bottom quads is unchanged); the lower halves get their own
                // rotation pass for natively-64 sheets.
                if (SKIN64_ACTIVE) {
                    boolean tall = img.getImage().getHeight() == 64;
                    // Era C (b1.8+) clients read the true 1.8 sheet: their
                    // bottom-quad UVs already follow the modern convention, so
                    // the classic bottom rotation must not run for them.
                    boolean modern = Agent.getBooleanSetting("lf.skin64.modern", false);
                    // Era C (b1.8 .. 1.0-rc2) reads true 64x64 sheets but has NO
                    // slim geometry - the Alex model landed in the real 1.8
                    // (2014) - the player boxes are always 4px there, and the
                    // modelC surgery re-UVs the left limbs onto the classic
                    // 4px bands. Normalize slim sheets: crop natively-tall
                    // ones to the top half, bake the 3px bands to 4px, and
                    // let the steve copy table rebuild the lower half. Slim
                    // knowledge: profile metadata when present, else the pixel
                    // probe (updateModelType ran at the top of this method).
                    // NO crop: alexToSteve relays the slim bands to the classic
                    // 4px positions IN PLACE, and its 64x64 branch covers the
                    // layer bands in BOTH halves (hat/body/arm shells at rows
                    // 32-63) - cropping would delete the outer shell art.
                    boolean slimKnown = skinData.modelKnown ? skinData.alex : lf$slimW == 3;
                    // When the era C slim route is armed (modelC gained the
                    // (FFI)V/(FI)V ctor copies and the render grow-0 sites take
                    // lf$slimW), the client renders 3x3 slim bands natively -
                    // NO bake, sheets pass through (64x32 sources get the slim
                    // copy table below).
                    boolean eraCNormalize = modern && slimKnown
                        && !Agent.getBooleanSetting("lf.skin64.eraCslim", false);
                    if (eraCNormalize) {
                        alexToSteve(img);
                    }
                    // the classic model has no overlay boxes beyond the hat, so
                    // the 1.8 layer bands are baked onto their base bands first;
                    // rotation then flips the combined bottom slots as one.
                    if (tall && OVERLAY_OUTER_BODY_TO_BASE) {
                        img = overlayLayers64(img);
                    }
                    if (ROTATE_BOTTOM_TEXTURES && !modern) {
                        rotateBottomTX(img);
                    }
                    // NO alex->steve bake here: a skin64-armed client renders
                    // slim geometry natively (the width rides lf$slimW into the
                    // model ctor). Re-laying a slim sheet into 4px steve arm
                    // positions would shift the 3px bands the slim boxes sample.
                    // (Era C is the exception - handled by eraCNormalize above.)
                    if (!tall) {
                        img = new ImageUtils(upgrade64(img.getImage(), true, !eraCNormalize && lf$slimW == 3));
                    } else if (ROTATE_BOTTOM_TEXTURES && !modern) {
                        rotateBottomLower(img);
                    }
                    // fallback only (gated inside): where no alpha-test bracket
                    // was armed, fill empty layer bands so shells never render black
                    fillEmptyLayerBands(img.getImage());
                    return img.getInByteForm();
                }

                // before 14w03a
                if (OVERLAY_OUTER_BODY_TO_BASE && img.getImage().getHeight() == 64) {
                    img = overlay64to32(img);
                }

                // before 1.8-pre1
                if (CONVERT_ALEX_TO_STEVE && skinData.alex) {
                    alexToSteve(img);
                }

                // before b1.9-pre1
                if (ROTATE_BOTTOM_TEXTURES) {
                    rotateBottomTX(img);
                }

                // before 14w03a
                if (SERVE_AS_64x32) {
                    img = img.crop(0, 0, 64, 32);
                }

                return img.getInByteForm();
            }
        } catch (Throwable t) {
            Logger.error("getFixedSkin", t);
        }
        return null;
    }

    /**
     * Single entry that decides the player-model arm width. Metadata is the
     * semantic source (ProfileHandler/MinecraftApi set alex only when the
     * profile says model=slim); sheets fetched without a model metadata flag
     * fall back to pixel detection. Every skin-handling path must go through
     * here - never set lf$slimW directly.
     */
    public static void updateModelType(MinecraftApi.SkinData skinData) {
        try {
            if (skinData == null || skinData.skin == null) {
                return;
            }
            if (skinData.modelKnown) {
                int w = skinData.alex ? 3 : 4;
                if (w != lf$slimW) {
                    lf$slimW = w;
                    requestModelRefresh();
                }
                slimDecided = true;
                proxyDecided = true;
                Logger.info("[skin64] arm width from profile metadata: " + (skinData.alex ? "slim (3)" : "classic (4)"));
                return;
            }
            // Remote sheets carry no model metadata and must never flip the
            // width once the local decision is in: lf$slimW is global and the
            // classic client renders every humanoid at one width (live c0.30:
            // fetching another player's sheet re-entered this path and rebuilt
            // the local model as 4px). Metadata above still overrides.
            if (proxyDecided) {
                return;
            }
            ImageUtils img = new ImageUtils(new ByteArrayInputStream(skinData.skin));
            applyPixelDecision(img.getImage());
            // decided from the raw served bytes: lock out the texman re-detect
            proxyDecided = true;
        } catch (Throwable t) {
            Logger.error("updateModelType", t);
        }
    }

    /**
     * Pixel-only route (client texture hook): no metadata available. Skipped
     * once the proxy path has decided - see proxyDecided.
     */
    public static void updateModelType(BufferedImage img) {
        try {
            if (proxyDecided) {
                return;
            }
            applyPixelDecision(img);
        } catch (Throwable t) {
            Logger.error("updateModelType", t);
        }
    }

    private static void applyPixelDecision(BufferedImage img) {
        int w = detectSlim(img) ? 3 : 4;
        if (w != lf$slimW) {
            lf$slimW = w;
            Logger.info("[skin64] arm width from texture pixels: " + (w == 3 ? "slim (3)" : "classic (4)"));
            requestModelRefresh();
        }
        slimDecided = true;
    }

    /**
     * Alpha fallback probe for the slim layout. The arm band is [d|w|d|w]:
     * steve paints the right-arm back face at (52,20)-(56,32); a slim sheet
     * (w=3) ends its back face at x=54, so cols 54..56 stay empty. Verified
     * against a live slim sheet (back 51..54 full, 54..56 zero).
     */
    public static boolean detectSlim(BufferedImage img) {
        if (img == null || img.getWidth() < 64 || img.getHeight() < 32) {
            return false;
        }
        for (int x = 54; x < 56; x++) {
            for (int y = 20; y < 32; y++) {
                if ((img.getRGB(x, y) >> 24 & 0xFF) != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Texture-load hook installed into the client's texture manager by the
     * skin64 addon: upgrades a freshly decoded 64x32 sheet to 64x64, but only
     * for the paths whose model actually got re-UV'd (fb and its subclasses:
     * player skin, zombie/skeleton, armor layers). Everything else - other mob
     * sheets, blocks, gui - must stay 64x32 or the unpatched UVs would read
     * garbage. The proxy path may already have upgraded the served bytes, in
     * which case the height check makes this a no-op.
     */
    public static BufferedImage upgradeIfNeeded(BufferedImage img, String path) {
        try {
            if (!SKIN64_ACTIVE || img == null || path == null) {
                return img;
            }
            // the player sheet is the slim signal carrier even when it needs no
            // upgrade (natively 64x64); other sheets must not touch the width.
            // No texture remap is needed: the client's UV formula (i+d+k*w) is
            // the same [d|w|d|w] layout a real 1.8 slim sheet is painted in.
            // Beta/Alpha load the player sheet as /mob/char.png (the classic
            // era uses /char.png); pigzombie rides the zombie model and needs
            // the same upgrade once the biped ctor is re-UV'd.
            if ("/char.png".equals(path) || "/mob/char.png".equals(path)) {
                updateModelType(img);
            }
            boolean skinSheet = path.equals("/char.png") || path.equals("/mob/char.png")
                || path.equals("/mob/zombie.png") || path.equals("/mob/pigzombie.png")
                || path.equals("/mob/skeleton.png");
            // mob sheets ride the player box layout (and the mirror copies the
            // re-UV'd left limbs need) but they have no 1.8 overlay art: the
            // layer-band fill would inflate them with a base-colored shell, and
            // on the skeleton even the base normalization is wrong - its limb
            // bands carry legitimate transparent gaps (bones, ribs) that
            // forceOpaque would paint black.
            boolean mobSheet = path.equals("/mob/zombie.png") || path.equals("/mob/pigzombie.png")
                || path.equals("/mob/skeleton.png");
            boolean skeletonSheet = path.equals("/mob/skeleton.png");
            if (img.getWidth() != 64 || img.getHeight() != 32) {
                // natively 64x64 sheets skip the upgrade but still need the
                // empty-band fill (the jar's char.png path lands here once the
                // proxy has served an upgraded sheet)
                if (skinSheet && img.getHeight() == 64) {
                    if (mobSheet) {
                        markMobSheet(img);
                    } else {
                        fillEmptyLayerBands(img);
                    }
                }
                return img;
            }
            if (path.startsWith("/armor/")) {
                return upgrade64(img, false);
            }
            if (skinSheet) {
                Logger.info("[skin64] texman upgrade: " + path + " " + img.getWidth() + "x" + img.getHeight() + " -> 64x64");
                // era C has no slim geometry: the jar default sheet is steve
                // and the 4px copy table is the only correct one there.
                boolean slimArms = !mobSheet && lf$slimW == 3
                    && !Agent.getBooleanSetting("lf.skin64.modern", false);
                BufferedImage out = upgrade64(img, !skeletonSheet, slimArms);
                if (mobSheet) {
                    markMobSheet(out);
                    return out;
                }
                return fillEmptyLayerBands(out);
            }
        } catch (Throwable t) {
            Logger.error("upgradeIfNeeded", t);
        }
        return img;
    }

    /**
     * 64x32 -> 64x64 using the 1.8 sheet-upgrade recipe: the left arm and left
     * leg bands (rows 48-64) become horizontally mirrored copies of the right
     * limb faces (rows 16-32), so a mirror=false box at (32,48)/(16,48) renders
     * the same pixels the classic mirror flag used to produce. normalize adds
     * the 1.8 alpha fixes (force-opaque base bands, strip alpha from fully
     * solid overlay bands); armor sheets only get the mirror copies.
     */
    public static BufferedImage upgrade64(BufferedImage src, boolean normalize) {
        return upgrade64(src, normalize, false);
    }

    /**
     * slimArms: the player sheet of a slim-width client. The re-UV'd left arm
     * box is 3px wide there, so its mirror band must be copied from the slim
     * right-arm bands (front 44..47, right 47..51, left 40..44, back 51..54):
     * a 4px-wide copy would land one column off the 3px box's UV windows.
     * Legs, mob sheets and armor plates are always the 4px table.
     */
    public static BufferedImage upgrade64(BufferedImage src, boolean normalize, boolean slimArms) {
        BufferedImage dst = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        for (int x = 0; x < 64; x++) {
            for (int y = 0; y < 32; y++) {
                dst.setRGB(x, y, src.getRGB(x, y));
            }
        }
        // {dx, dy, w, h, sx, sy}: dest left edge, source left edge, read flipped.
        // All sources live in rows 16-32, all dests in rows 48-64: no overlap.
        int[][] legCopies = {
            {20, 48, 4, 4, 4, 16},
            {24, 48, 4, 4, 8, 16},
            {16, 52, 4, 12, 8, 20},
            {20, 52, 4, 12, 4, 20},
            {24, 52, 4, 12, 0, 20},
            {28, 52, 4, 12, 12, 20},
        };
        int[][] armCopies = slimArms ? new int[][]{
            {36, 48, 3, 4, 44, 16},   // top    <- slim top 44..47
            {39, 48, 3, 4, 47, 16},   // bottom <- slim bottom 47..50
            {32, 52, 4, 12, 47, 20},  // left   <- slim right 47..51
            {36, 52, 3, 12, 44, 20},  // front  <- slim front 44..47
            {39, 52, 4, 12, 40, 20},  // right  <- slim left 40..44
            {43, 52, 3, 12, 51, 20},  // back   <- slim back 51..54
        } : new int[][]{
            {36, 48, 4, 4, 44, 16},
            {40, 48, 4, 4, 48, 16},
            {32, 52, 4, 12, 48, 20},
            {36, 52, 4, 12, 44, 20},
            {40, 52, 4, 12, 40, 20},
            {44, 52, 4, 12, 52, 20},
        };
        int[][] copies = new int[legCopies.length + armCopies.length][];
        System.arraycopy(legCopies, 0, copies, 0, legCopies.length);
        System.arraycopy(armCopies, 0, copies, legCopies.length, armCopies.length);
        for (int c = 0; c < copies.length; c++) {
            int dx = copies[c][0], dy = copies[c][1], w = copies[c][2];
            int h = copies[c][3], sx = copies[c][4], sy = copies[c][5];
            for (int i = 0; i < w; i++) {
                for (int j = 0; j < h; j++) {
                    dst.setRGB(dx + i, dy + j, src.getRGB(sx + w - 1 - i, sy + j));
                }
            }
        }
        if (normalize) {
            forceOpaque(dst, 0, 0, 32, 16);
            clearAlphaIfSolid(dst, 32, 0, 64, 32);
            forceOpaque(dst, 0, 16, 64, 32);
            clearAlphaIfSolid(dst, 0, 32, 16, 48);
            clearAlphaIfSolid(dst, 16, 32, 40, 48);
            clearAlphaIfSolid(dst, 40, 32, 56, 48);
            clearAlphaIfSolid(dst, 0, 48, 16, 64);
            forceOpaque(dst, 16, 48, 48, 64);
            clearAlphaIfSolid(dst, 48, 48, 64, 64);
        }
        return dst;
    }

    /** {x1,y1,x2,y2,sx,sy}: 1.8 layer band -> its base band on a 64x64 sheet. */
    private static final int[][] LAYER_TO_BASE = {
        {16, 32, 40, 48, 16, 16},   // torso layer   <- torso base
        {40, 32, 56, 48, 40, 16},   // right arm     <- right arm base
        {0, 32, 16, 48, 0, 16},     // right leg     <- right leg base
        {48, 48, 64, 64, 32, 48},   // left arm      <- mirrored left arm base
        {0, 48, 16, 64, 16, 48},    // left leg      <- mirrored left leg base
    };

    /**
     * Copy the base band pixel under every transparent pixel of a 1.8 layer
     * band (see FILL_EMPTY_LAYERS), so the shell renders the base color where
     * the overlay is unpainted and its own art where painted. Per-pixel (not
     * per-band): real skins carry sparse overlay art, and a band-level skip
     * would leave the unpainted gaps rendering black over the base. Mutates
     * and returns the sheet; no-op off the fill eras and on anything but a
     * 64x64 image.
     */
    public static BufferedImage fillEmptyLayerBands(BufferedImage img) {
        if (!FILL_EMPTY_LAYERS || img == null || img.getWidth() < 64 || img.getHeight() < 64) {
            return img;
        }
        for (int c = 0; c < LAYER_TO_BASE.length; c++) {
            int[] b = LAYER_TO_BASE[c];
            for (int x = b[0]; x < b[2]; x++) {
                for (int y = b[1]; y < b[3]; y++) {
                    if ((img.getRGB(x, y) >> 24 & 0xFF) < 128) {
                        img.setRGB(x, y, img.getRGB(b[4] + x - b[0], b[5] + y - b[1]));
                    }
                }
            }
        }
        return img;
    }

    /**
     * texman upload hook (installed on the (BufferedImage)I dynamic loader by
     * the skin64 addon): downloaded player sheets bypass the path whitelist,
     * so they get the same empty-band fill at upload time.
     */
    /**
     * Mob sheets identified at the path-gated decode hook. The upload hook sees
     * only the BufferedImage, but the same instance flows decode -> cache ->
     * upload, so the registry lets it skip the player-only band fill. Weak keys:
     * unloaded textures drop out with the image.
     */
    private static final java.util.WeakHashMap<BufferedImage, Boolean> MOB_SHEETS =
        new java.util.WeakHashMap<BufferedImage, Boolean>();

    private static void markMobSheet(BufferedImage img) {
        if (img != null) {
            MOB_SHEETS.put(img, Boolean.TRUE);
        }
    }

    public static BufferedImage fixSkinBands(BufferedImage img) {
        try {
            if (img != null && img.getWidth() == 64 && img.getHeight() == 64
                && !MOB_SHEETS.containsKey(img)) {
                fillEmptyLayerBands(img);
            }
        } catch (Throwable t) {
            Logger.error("fixSkinBands", t);
        }
        return img;
    }

    /** Left leg/arm bottom quads (rows 48-52), rotated like rotateBottomTX does for the upper half. */
    public static void rotateBottomLower(ImageUtils img) {
        // left leg bottom
        img.setArea(24, 48, img.crop(24, 48, 4, 4).flip(false, true).getImage());
        // left arm bottom
        img.setArea(40, 48, img.crop(40, 48, 4, 4).flip(false, true).getImage());
        // A-route layer boxes: the five 1.8 layer bands' bottom quads follow
        // the same client convention as the base bands (steve geometry; the
        // slim 1px shift of the right-arm bottom is tolerated, as for bases)
        img.setArea(28, 32, img.crop(28, 32, 8, 4).flip(false, true).getImage());
        img.setArea(48, 32, img.crop(48, 32, 4, 4).flip(false, true).getImage());
        img.setArea(8, 32, img.crop(8, 32, 4, 4).flip(false, true).getImage());
        img.setArea(56, 48, img.crop(56, 48, 4, 4).flip(false, true).getImage());
        img.setArea(8, 48, img.crop(8, 48, 4, 4).flip(false, true).getImage());
    }

    private static void forceOpaque(BufferedImage img, int x1, int y1, int x2, int y2) {
        for (int x = x1; x < x2; x++) {
            for (int y = y1; y < y2; y++) {
                img.setRGB(x, y, img.getRGB(x, y) | 0xFF000000);
            }
        }
    }

    /** 1.8 semantics: strip alpha only when the band has no translucent pixel at all. */
    private static void clearAlphaIfSolid(BufferedImage img, int x1, int y1, int x2, int y2) {
        for (int x = x1; x < x2; x++) {
            for (int y = y1; y < y2; y++) {
                if ((img.getRGB(x, y) >> 24 & 0xFF) < 128) {
                    return;
                }
            }
        }
        for (int x = x1; x < x2; x++) {
            for (int y = y1; y < y2; y++) {
                img.setRGB(x, y, img.getRGB(x, y) & 0xFFFFFF);
            }
        }
    }

    public static void rotateBottomTX(ImageUtils img) {
        // bottom head
        img.setArea(16, 0, img.crop(16, 0, 8, 8).flip(false, true).getImage());
        // bottom head layer
        img.setArea(48, 0, img.crop(48, 0, 8, 8).flip(false, true).getImage());

        // bottom feet
        img.setArea(8, 16, img.crop(8, 16, 4, 4).flip(false, true).getImage());
        // bottom hand
        img.setArea(48, 16, img.crop(48, 16, 4, 4).flip(false, true).getImage());
        // bottom torso
        img.setArea(28, 16, img.crop(28, 16, 8, 4).flip(false, true).getImage());
    }

    /**
     * skin64 mode: bake the five 1.8 layer bands onto their base bands with
     * alpha-over (the classic model only renders the hat as a real overlay
     * box). The left-limb layers land in the lower half, where the surgery
     * moved the left boxes to. src/dst regions are pairwise disjoint, so the
     * order below is irrelevant.
     */
    public static ImageUtils overlayLayers64(ImageUtils img) {
        // torso layer (16,32)-(40,48) -> torso base
        img.setArea(16, 16, img.crop(16, 32, 24, 16).getImage(), false);
        // right arm layer (40,32)-(56,48) -> right arm base
        img.setArea(40, 16, img.crop(40, 32, 16, 16).getImage(), false);
        // right leg layer (0,32)-(16,48) -> right leg base
        img.setArea(0, 16, img.crop(0, 32, 16, 16).getImage(), false);
        // left arm layer (48,48)-(64,64) -> left arm base (32,48)
        img.setArea(32, 48, img.crop(48, 48, 16, 16).getImage(), false);
        // left leg layer (0,48)-(16,64) -> left leg base (16,48)
        img.setArea(16, 48, img.crop(0, 48, 16, 16).getImage(), false);
        return img;
    }

    public static ImageUtils overlay64to32(ImageUtils img) {
        // 32-64 body
        return img.setArea(0, 16, img.crop(0, 32, 56, 16).getImage(), false);
    }

    public static ImageUtils overlayHeadLayer(ImageUtils img) {
        return img.setArea(0, 0, img.crop(32, 0, 32, 16).getImage(), false);
    }

    public static void alexToSteve(ImageUtils img) {
        // base right arm
        img.setArea(48, 20, img.crop(47, 20, 7, 12).getImage());
        img.setArea(47, 20, img.crop(46, 20, 1, 12).getImage());
        img.setArea(53, 20, img.crop(52, 20, 3, 12).getImage());

        // base right hand and shoulder
        img.setArea(48, 16, img.crop(47, 16, 3, 4).getImage());
        img.setArea(47, 16, img.crop(46, 16, 1, 4).getImage());
        img.setArea(51, 16, img.crop(50, 16, 1, 4).getImage());

        if (img.getImage().getHeight() == 64) {
            // overlayed right arm
            img.setArea(48, 36, img.crop(47, 36, 7, 12).getImage());
            img.setArea(47, 36, img.crop(46, 36, 1, 12).getImage());
            img.setArea(53, 36, img.crop(52, 36, 3, 12).getImage());

            // overlayed right hand and shoulder
            img.setArea(48, 32, img.crop(47, 32, 3, 4).getImage());
            img.setArea(47, 32, img.crop(46, 32, 1, 4).getImage());
            img.setArea(51, 32, img.crop(50, 32, 1, 4).getImage());


            // overlayed left arm
            img.setArea(53, 52, img.crop(52, 52, 10, 12).getImage());
            img.setArea(63, 52, img.crop(62, 52, 1, 12).getImage());

            // overlayed left hand and shoulder
            img.setArea(57, 48, img.crop(55, 48, 3, 4).getImage());
            img.setArea(53, 48, img.crop(52, 48, 3, 4).getImage());
            img.setArea(56, 48, img.crop(57, 48, 1, 4).getImage());


            // base left arm
            img.setArea(37, 52, img.crop(36, 52, 10, 12).getImage());
            img.setArea(47, 52, img.crop(46, 52, 1, 12).getImage());

            // base left hand and shoulder
            img.setArea(41, 48, img.crop(39, 48, 3, 4).getImage());
            img.setArea(37, 48, img.crop(36, 48, 3, 4).getImage());
            img.setArea(40, 48, img.crop(41, 48, 1, 4).getImage());
        }
    }
}
