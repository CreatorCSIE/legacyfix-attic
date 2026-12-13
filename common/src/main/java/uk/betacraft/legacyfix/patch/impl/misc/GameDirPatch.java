package uk.betacraft.legacyfix.patch.impl.misc;

import javassist.CtClass;
import javassist.CtConstructor;
import javassist.CtMethod;
import uk.betacraft.legacyfix.patch.api.CtTransformer;
import uk.betacraft.legacyfix.patch.api.Patch;
import uk.betacraft.legacyfix.patch.api.PatchPool;
import uk.betacraft.legacyfix.proxy.GameArgs;

import java.io.File;

public class GameDirPatch extends Patch {
    public GameDirPatch() {
        super("game-dir", "Redirects Minecraft to the intended game directory", true, true);
    }

    @Override
    public void apply(PatchPool patchPool) throws Exception {
        final CtClass fileClass = patchPool.getRawClass("java.io.File");
        final CtClass fileFilterClass = patchPool.getRawClass("java.io.FileFilter");
        patchPool.addCtTransformer("java.io.File", new CtTransformer() {
            public void transform(CtClass ctClass) throws Exception {
                CtConstructor fileConstructor = ctClass.getDeclaredConstructor(new CtClass[]{Patch.CT_STRING, Patch.CT_STRING});
                fileConstructor.insertBefore("" +
                    "if ($1.equals(System.getenv(\"APPDATA\")) || $1.equals(System.getProperty(\"user.home\"))) {" +
                    "    if ($2.startsWith(\".minecraft/\") || $2.startsWith(\"minecraft/\") || " +
                    "               $2.startsWith(\"Library/Application Support/minecraft\")) {" +
                    "        $1 = null;" +
                    "        Class assetUtils = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.proxy.assets.AssetUtils\");" +
                    "        $2 = (String) assetUtils.getMethod(\"getRelativePathToGameDir\", new Class[] {String.class}).invoke(null, new Object[] {$2});" +
                    "    }" +
                    "}"
                );

                CtConstructor fileConstructor2 = ctClass.getDeclaredConstructor(new CtClass[]{fileClass, Patch.CT_STRING});
                fileConstructor2.insertBefore("" +
                    // Indev F7 map renders: the game builds new File(new File(user.home), name).
                    // Swapping the base here fixes all four symptoms at once: the exists()
                    // numbering probe, the FileOutputStream target, the "Saving as <toString()>"
                    // log line, and the constant-name (minecraft_map.png) era builds.
                    "try {" +
                    "    if ($1 != null && $2 != null && ($2.startsWith(\"mc_map_\") || $2.equals(\"minecraft_map.png\"))" +
                    "            && $1.getPath().equals(System.getProperty(\"user.home\", \".\"))) {" +
                    "        Class patchHelper = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.patch.impl.misc.GameDirPatch\");" +
                    "        $1 = (java.io.File) patchHelper.getMethod(\"getScreenshotsBaseDir\", null).invoke(null, null);" +
                    "    }" +
                    "} catch (ClassNotFoundException e) {} catch (Throwable t) {}" +
                    "try {" +
                    "    if ($1.path.contains(\"assets\") && $2.equals(\"skins\")) {" +
                    "        Class assetUtils = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.proxy.assets.AssetUtils\");" +
                    "        if (((Boolean) assetUtils.getMethod(\"isExpectedAssetsDir\", new Class[] {String.class}).invoke(null, new Object[] {$1.path})).booleanValue()) {" +
                    "            $1 = (java.io.File) assetUtils.getMethod(\"getCacheDirectory\", null).invoke(null, null);" +
                    "        }" +
                    "    }" +
                    "} catch (ClassNotFoundException e) {} catch (Throwable t) { t.printStackTrace(); }"
                );

                // Narrowed to the indev map-render names: a blanket ".png" match
                // redirected every unrelated png existence query under user.home.
                CtMethod existsMethod = ctClass.getDeclaredMethod("exists");
                existsMethod.insertAfter("" +
                    "if (!($r)$_) {" +
                    "    try {" +
                    "        if (System.getProperty(\"assets-loaded\", \"false\").equals(\"true\")) {" +
                    "            Class assetUtils = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.proxy.assets.AssetUtils\");" +
                    "            Object asset = assetUtils.getMethod(\"getAssetPathFromExpectedPath\", new Class[] {String.class}).invoke(null, new Object[] {$0.path});" +
                    "            if (asset != null) {" +
                    "                return true;" +
                    "            }" +
                    "        }" +
                    "        String lfName = $0.getName();" +
                    "        if (lfName.startsWith(\"mc_map_\") || lfName.equals(\"minecraft_map.png\")) {" +
                    "            Class patchHelper = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.patch.impl.misc.GameDirPatch\");" +
                    "            java.io.File newFile = (java.io.File) patchHelper.getMethod(\"getIndevMapRenderFromExpectedPath\", new Class[] {java.io.File.class}).invoke(null, new Object[] {$0});" +
                    "            if (newFile != null) {" +
                    "                return newFile.exists();" +
                    "            }" +
                    "        }" +
                    "    } catch (ClassNotFoundException e) {} catch (Throwable t) { t.printStackTrace(); }" +
                    "}"
                );

                CtMethod lengthMethod = ctClass.getDeclaredMethod("length");
                lengthMethod.insertAfter("" +
                    "if (($r)$_ == 0L) {" +
                    "    try {" +
                    "        if (System.getProperty(\"assets-loaded\", \"false\").equals(\"true\")) {" +
                    "            Class assetUtils = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.proxy.assets.AssetUtils\");" +
                    "            Long size = (Long) assetUtils.getMethod(\"getAssetSizeFromExpectedPath\", new Class[] {String.class}).invoke(null, new Object[] {$0.path});" +
                    "            if (size.longValue() != -1L) {" +
                    "                return size.longValue();" +
                    "            }" +
                    "        }" +
                    "    } catch (ClassNotFoundException e) {} catch (Throwable t) { t.printStackTrace(); }" +
                    "}"
                );

                CtMethod listFilesMethod = ctClass.getDeclaredMethod("listFiles");
                listFilesMethod.insertBefore("" +
                    "try {" +
                    "    if ($0.path.contains(\"assets\")) {" +
                    "        Class assetUtils = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.proxy.assets.AssetUtils\");" +
                    "        if (((Boolean) assetUtils.getMethod(\"isExpectedAssetsDir\", new Class[] {String.class}).invoke(null, new Object[] {$0.path})).booleanValue()) {" +
                    "            return (java.io.File[]) assetUtils.getMethod(\"getAssetsAsFileArray\", null).invoke(null, null);" +
                    "        }" +
                    "    }" +
                    "} catch (ClassNotFoundException e) {} catch (Throwable t) { t.printStackTrace(); }"
                );

                CtMethod listFiles2Method = ctClass.getDeclaredMethod("listFiles", new CtClass[]{fileFilterClass});
                listFiles2Method.insertBefore("" +
                    "try {" +
                    "    if ($0.path.contains(\"assets\")) {" +
                    "        Class assetUtils = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.proxy.assets.AssetUtils\");" +
                    "        if (((Boolean) assetUtils.getMethod(\"isExpectedAssetsDir\", new Class[] {String.class}).invoke(null, new Object[] {$0.path})).booleanValue()) {" +
                    "            return (java.io.File[]) assetUtils.getMethod(\"getAssetsAsFileArray\", null).invoke(null, null);" +
                    "        }" +
                    "    }" +
                    "} catch (ClassNotFoundException e) {} catch (Throwable t) { t.printStackTrace(); }"
                );

                CtMethod isDirectoryMethod = ctClass.getDeclaredMethod("isDirectory");
                isDirectoryMethod.insertAfter("" +
                    "if (!($r)$_) {" +
                    "    try {" +
                    "        if ($0.path.contains(\"assets\")) {" +
                    "            Class assetUtils = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.proxy.assets.AssetUtils\");" +
                    "            return ((Boolean) assetUtils.getMethod(\"isExpectedAssetsDir\", new Class[] {String.class}).invoke(null, new Object[] {$0.path})).booleanValue();" +
                    "        }" +
                    "    } catch (ClassNotFoundException e) {} catch (Throwable t) { t.printStackTrace(); }" +
                    "}"
                );
            }
        });

        patchPool.addCtTransformer("java.io.FileInputStream", new CtTransformer() {
            public void transform(CtClass ctClass) throws Exception {
                CtConstructor fileInputStreamConstructor = ctClass.getDeclaredConstructor(new CtClass[]{fileClass});
                fileInputStreamConstructor.insertBefore("" +
                    "try {" +
                    "    if (System.getProperty(\"assets-loaded\", \"false\").equals(\"true\")) {" +
                    "        Class assetUtils = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.proxy.assets.AssetUtils\");" +
                    "        String asset = (String) assetUtils.getMethod(\"getAssetPathFromExpectedPath\", new Class[] {String.class}).invoke(null, new Object[] {$1.getPath()});" +
                    "        if (asset != null) {" +
                    "            $1 = new java.io.File(asset);" +
                    "        }" +
                    "    }" +
                    "} catch (ClassNotFoundException e) {} catch (Throwable t) { t.printStackTrace(); }"
                );
            }
        });

        patchPool.addCtTransformer("java.io.FileOutputStream", new CtTransformer() {
            public void transform(CtClass ctClass) throws Exception {
                CtConstructor fileOutputStreamConstructor = ctClass.getDeclaredConstructor(new CtClass[]{fileClass});
                fileOutputStreamConstructor.insertBefore(
                    "if ($1 != null && ($1.getName().startsWith(\"mc_map_\") || $1.getName().equals(\"minecraft_map.png\"))) {" +
                        "try {" +
                        "    Class patchHelper = Thread.currentThread().getContextClassLoader().loadClass(\"uk.betacraft.legacyfix.patch.impl.misc.GameDirPatch\");" +
                        "    java.io.File newFile = (java.io.File) patchHelper.getMethod(\"getIndevMapRenderFromExpectedPath\", new Class[] {java.io.File.class}).invoke(null, new Object[] {$1});" +
                        "    if (newFile != null) {" +
                        "        $1 = newFile;" +
                        "    }" +
                        "} catch (ClassNotFoundException e) {} catch (Throwable t) { t.printStackTrace(); }" +
                    "}"
                );
            }
        });
    }

    /**
     * Screenshots dir as a File, created on demand: the FileOutputStream leg needs
     * an existing parent, and GameArgs.getScreenshotsDir() only computes the path.
     * Honours the lf.screenshotsDir override key through GameArgs.
     */
    @SuppressWarnings("unused")
    public static File getScreenshotsBaseDir() {
        File dir = new File(GameArgs.getScreenshotsDir());
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    @SuppressWarnings("unused")
    public static File getIndevMapRenderFromExpectedPath(File file) {
        String fileName = file.getName();
        if ((!fileName.startsWith("mc_map_") && !fileName.equals("minecraft_map.png")) ||
            !fileName.endsWith(".png")
        ) {
            return null;
        }

        // Single-arg construction: the patched File(File,String) ctor would rewrite a
        // user.home base to the screenshots dir and destroy the "expected" comparison.
        File expectedFile = new File(
            System.getProperty("user.home", ".") + File.separator + fileName).getAbsoluteFile();
        // Only user.home-side paths redirect: a file already in the screenshots dir must
        // return null, or the exists() fallback leg would recurse into itself.
        if (file.getAbsoluteFile().getPath().equals(expectedFile.getPath())) {
            return new File(getScreenshotsBaseDir(), fileName).getAbsoluteFile();
        }
        return null;
    }
}
