package io.github.freehij.loader;

import io.github.freehij.loader.annotation.AdvancedAt;
import io.github.freehij.loader.annotation.Inject;
import io.github.freehij.loader.annotation.Local;
import io.github.freehij.loader.annotation.NotSpecified;
import io.github.freehij.loader.constant.AccessMode;
import io.github.freehij.loader.constant.ArgMode;
import io.github.freehij.loader.constant.At;
import io.github.freehij.loader.constant.FailStrategy;
import io.github.freehij.loader.constant.FinalMode;
import io.github.freehij.loader.constant.InterfaceOperation;
import io.github.freehij.loader.constant.Shift;
import io.github.freehij.loader.util.AnnotationParser;
import io.github.freehij.loader.util.AnnotationParser.NFieldData;
import io.github.freehij.loader.util.AnnotationParser.NLocalData;
import io.github.freehij.loader.util.AnnotationParser.ParsedParameter;
import io.github.freehij.loader.util.Logger;
import net.lenni0451.classtransform.TransformerManager;
import net.lenni0451.classtransform.utils.tree.IClassProvider;
import org.objectweb.asm.*;

import java.io.*;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

@SuppressWarnings("deprecation")
public class Loader {
    static final String VERSION = "a1.0.0";
    static final Map<String, List<InjectionPoint>> injectionPoints = new HashMap<>();
    static final Map<String, List<FieldFlagsPoint>> fieldFlags = new HashMap<>();
    static final Map<String, List<InterfaceSetupPoint>> interfaceSetups = new HashMap<>();
    static final Map<String, Set<String>> handlerMethods = new HashMap<>();
    static final Map<String, Supplier<byte[]>> transformersBytes = new HashMap<>();
    static final List<ModInfo> mods = new ArrayList<>();
    static final List<URL> modUrls = new ArrayList<>();
    static final TransformerManager transformerManager = new TransformerManager(new ModClassProvider());

    static class ModClassProvider implements IClassProvider {
        @Override
        public byte[] getClass(String name) throws ClassNotFoundException {
            Supplier<byte[]> bytes = transformersBytes.get(name);
            if (bytes == null) throw new ClassNotFoundException("Class " + name + " not found.");
            return bytes.get();
        }

        @Override
        public Map<String, Supplier<byte[]>> getAllClasses() {
            return transformersBytes;
        }
    }

    public static void premain(String args, Instrumentation inst) {
        defineMods();
        processInjectionClass("io/github/freehij/injections/PaperclipClassPathFixer",
                Thread.currentThread().getContextClassLoader());
        processInjectionClass("io/github/freehij/injections/VanillaServerClassPathFixer",
                Thread.currentThread().getContextClassLoader());
        if (hasFabricOrQuilt()) {
            processInjectionClass("io/github/freehij/injections/KnotClassPathFixer",
                    Thread.currentThread().getContextClassLoader());
            processInjectionClass("io/github/freehij/injections/KntFixr2",
                    Thread.currentThread().getContextClassLoader());
        } else if (hasNeoForge()) {
            processInjectionClass("io/github/freehij/injections/FancyMLClassPathFixer",
                    Thread.currentThread().getContextClassLoader());
        } else {
            for (URL url : modUrls) {
                try {
                    inst.appendToSystemClassLoaderSearch(new JarFile(url.getFile()));
                } catch (IOException e) {
                    System.err.println("Failed to add mod JAR to System ClassLoader search path: " + url);
                    e.printStackTrace(Logger.STDOUT);
                }
            }
        }
        scanInjections();
        for (List<InjectionPoint> injectionPoints : injectionPoints.values()) {
            injectionPoints.sort(Comparator.comparingInt(p -> p.inject.priority()));
        }
        inst.addTransformer(new Transformer(), true);
        transformerManager.hookInstrumentation(inst);
    }

    static boolean hasFabricOrQuilt() {
        try {
            Class.forName("net.fabricmc.loader.impl.FabricLoaderImpl");
            return true;
        } catch (ClassNotFoundException ignored) {}
        try {
            Class.forName("net.fabricmc.installer.Main");
            return true;
        } catch (ClassNotFoundException ignored) {}
        return false;
    }

    static boolean hasNeoForge() {
        try {
            Class.forName("net.neoforged.fml.startup.Client");
            return true;
        } catch (ClassNotFoundException ignored) {}
        return false;
    }

    static void defineMods() {
        mods.add(new ModInfo(
                "loader",
                "Loader",
                VERSION,
                "freehij",
                "Synthetic loader modid for dependency checking.",
                "No license",
                new ArrayList<>(),
                new ArrayList<>(),
                new HashMap<>(),
                null
        ));
        loadMods();
        Logger.info("Found mods:", "Loader");
        for (ModInfo mod : mods) {
            Logger.info("	- " + mod.toString(), "Loader");
        }
    }

    static void loadMods() {
        try {
            Path modsDir = Paths.get("mods");
            if (!Files.exists(modsDir)) {
                Files.createDirectories(modsDir);
            }

            try (DirectoryStream<Path> stream = Files.newDirectoryStream(modsDir, "*.{jar,zip}")) {
                for (Path jarPath : stream) {
                    try (JarFile jar = new JarFile(jarPath.toFile())) {
                        JarEntry config = jar.getJarEntry("mod.properties");
                        if (config == null) continue;
                        Properties props = new Properties();
                        props.load(jar.getInputStream(config));
                        Map<String, String> fields = new HashMap<>();
                        for (String key : props.stringPropertyNames()) fields.put(key, props.getProperty(key));
                        String modid = props.getProperty("modid");
                        String name = props.getProperty("name");
                        String version = props.getProperty("version");
                        if (modid == null || modid.trim().isEmpty() ||
                                version == null || version.trim().isEmpty())
                            throw new ModLoadingError("Missing required fields in mod.properties for " + jarPath);
                        if (name == null || name.trim().isEmpty()) name = modid;
                        ModInfo mod = new ModInfo(
                                modid.toLowerCase(),
                                name,
                                version,
                                props.getProperty("creator", "-"),
                                props.getProperty("description", "No description"),
                                props.getProperty("license", "No license"),
                                Arrays.asList(props.getProperty("injections", "").replace('.', '/').split(",")),
                                Arrays.asList(props.getProperty("transformers", "").replace('.', '/').split(",")),
                                fields,
                                jarPath
                        );
                        mods.add(mod);
                        modUrls.add(jarPath.toUri().toURL());
                    }
                }
            }
        } catch (IOException e) {
            e.printStackTrace(Logger.STDOUT);
        }
    }

    static void scanInjections() {
        URL[] urls = modUrls.toArray(new URL[0]);
        try (URLClassLoader modLoader = new URLClassLoader(urls, Thread.currentThread().getContextClassLoader())) {
            for (ModInfo mod : mods) {
                for (String className : mod.injections) {
                    if (!className.isEmpty()) processInjectionClass(className, modLoader);
                }
                if (mod.jarPath == null) continue;
                try (JarFile jar = new JarFile(mod.jarPath.toFile())) {
                    for (String className : mod.transformers) {
                        if (className.isEmpty()) continue;
                        String entryName = className.replace('.', '/');
                        if (!entryName.endsWith(".class")) entryName += ".class";
                        try (InputStream in = jar.getInputStream(jar.getEntry(entryName))) {
                            byte[] bytes = in.readAllBytes();
                            transformersBytes.put(className, () -> bytes);
                            transformerManager.addTransformer(className);
                        }
                    }
                }
            }
        } catch (Exception e) {
            e.printStackTrace(Logger.STDOUT);
        }
    }

    static void processInjectionClass(String className, ClassLoader loader) {
        AnnotationParser.ParsedClass parsed = AnnotationParser.parseClassForInjections(className, loader);
        for (AnnotationParser.ParsedMethod method : parsed.methods) {
            handlerMethods.computeIfAbsent(className, k -> new HashSet<>())
                    .add(method.name + method.descriptor);
        }
        if (parsed.editClassTarget != null) {
            for (String targetClassName : parsed.editClassTarget) {
                for (AnnotationParser.ParsedMethod method : parsed.methods) {
                    injectionPoints.computeIfAbsent(targetClassName, k -> new ArrayList<>())
                            .add(new InjectionPoint(
                                    method.inject,
                                    targetClassName,
                                    className,
                                    method.name,
                                    method.parameters
                            ));
                }
                for (AnnotationParser.ParsedInterfaceSetup setup : parsed.interfaceSetups) {
                    interfaceSetups.computeIfAbsent(targetClassName, k -> new ArrayList<>())
                            .add(new InterfaceSetupPoint(setup.targets, setup.operation));
                }
            }
        }
        for (AnnotationParser.ParsedFieldFlags parsedFlag : parsed.fieldFlags) {
            fieldFlags.computeIfAbsent(parsedFlag.owner, k -> new ArrayList<>())
                    .add(new FieldFlagsPoint(parsedFlag.names, parsedFlag.access, parsedFlag.finalMode,
                            parsedFlag.failStrategy, className));
        }
    }

    public static List<URL> getModUrls() {
        return Collections.unmodifiableList(modUrls);
    }

    public static List<ModInfo> getMods() {
        return Collections.unmodifiableList(mods);
    }

    public record ModInfo(String id, String name, String version, String creator,
                          String description, String license, List<String> injections,
                          List<String> transformers, Map<String, String> fields, Path jarPath) {
        @Override
        public String toString() {
            return name + " (" + id + ") " + version + " by " + creator;
        }
    }

    static class ModLoadingError extends RuntimeException {
        ModLoadingError(String message) {
            super(message);
        }
    }

    static class InjectionPoint {
        final Inject inject;
        final String targetClass, handlerClass, handlerMethod;
        final List<ParsedParameter> parameters;
        public boolean satisfied = false;

        public InjectionPoint(Inject inject, String targetClass, String handlerClass, String handlerMethod,
                              List<ParsedParameter> parameters) {
            this.inject = inject;
            this.targetClass = targetClass;
            this.handlerClass = handlerClass;
            this.handlerMethod = handlerMethod;
            this.parameters = parameters;
        }

        @Override
        public String toString() {
            return handlerClass + " -> " + handlerMethod;
        }
    }

    static class FieldFlagsPoint {
        final String[] names;
        final AccessMode access;
        final FinalMode finalMode;
        final FailStrategy failStrategy;
        final String handlerClass;
        final Set<String> satisfied = new HashSet<>();

        public FieldFlagsPoint(String[] names, AccessMode access, FinalMode finalMode,
                               FailStrategy failStrategy, String handlerClass) {
            this.names = names;
            this.access = access;
            this.finalMode = finalMode;
            this.failStrategy = failStrategy;
            this.handlerClass = handlerClass;
        }

        boolean contains(String name) {
            for (String n : names) if (n.equals(name)) return true;
            return false;
        }

        @Override
        public String toString() {
            return handlerClass + " fieldFlags " + Arrays.toString(names);
        }
    }

    static class InterfaceSetupPoint {
        final String[] targets;
        final InterfaceOperation operation;

        InterfaceSetupPoint(String[] targets, InterfaceOperation operation) {
            this.targets = targets;
            this.operation = operation;
        }
    }

    record LocalVarInfo(String name, String descriptor) { }

    static class Transformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader l, String className, Class<?> c, ProtectionDomain d, byte[] buffer) {
            boolean isTarget = injectionPoints.containsKey(className) || fieldFlags.containsKey(className)
                    || interfaceSetups.containsKey(className);
            boolean isHandler = handlerMethods.containsKey(className);
            if (!isTarget && !isHandler) return null;

            try {
                byte[] result = buffer;
                if (isHandler) result = publicizeHandlers(className, result);
                if (isTarget) result = transformTarget(className, result);
                return result;
            } catch (Throwable t) {
                t.printStackTrace(Logger.STDOUT);
                return null;
            }
        }

        static byte[] publicizeHandlers(String className, byte[] buffer) {
            Set<String> methods = handlerMethods.get(className);
            if (methods == null || methods.isEmpty()) return buffer;
            ClassReader cr = new ClassReader(buffer);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                @Override
                protected String getCommonSuperClass(String a, String b) {
                    try {
                        return super.getCommonSuperClass(a, b);
                    } catch (Throwable e) {
                        return "java/lang/Object";
                    }
                }
            };
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    if (methods.contains(name + desc)) {
                        access = (access | Opcodes.ACC_PUBLIC) & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED);
                    }
                    return super.visitMethod(access, name, desc, sig, ex);
                }
            }, 0);
            return cw.toByteArray();
        }

        static byte[] transformTarget(String className, byte[] buffer) {
            Logger.debug("Loading " + className, Loader.class);
            ClassReader cr = new ClassReader(buffer);
            Map<String, Map<Integer, LocalVarInfo>> localInfo = Collections.emptyMap();
            List<InjectionPoint> points = injectionPoints.get(className);
            if (points != null) {
                for (InjectionPoint point : points) {
                    if (point.inject.dumpLocals()) {
                        localInfo = collectLocalVariableInfo(cr);
                        break;
                    }
                }
            }
            Map<String, Boolean> fieldStaticness = collectStaticFields(cr);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            cr.accept(new InjectionClassVisitor(cw, className, localInfo, fieldStaticness), 0);
            return cw.toByteArray();
        }
    }

    static Map<String, Map<Integer, LocalVarInfo>> collectLocalVariableInfo(ClassReader cr) {
        Map<String, Map<Integer, LocalVarInfo>> result = new HashMap<>();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                Map<Integer, LocalVarInfo> locals = result.computeIfAbsent(name + desc, k -> new HashMap<>());
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLocalVariable(String lname, String ldesc, String lsig,
                                                   Label start, Label end, int index) {
                        locals.put(index, new LocalVarInfo(lname, ldesc));
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        return result;
    }

    static Map<String, Boolean> collectStaticFields(ClassReader cr) {
        Map<String, Boolean> result = new HashMap<>();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String sig, Object value) {
                result.put(name, (access & Opcodes.ACC_STATIC) != 0);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return result;
    }

    static class InjectionClassVisitor extends ClassVisitor {
        final String className;
        final List<InjectionPoint> points;
        final List<FieldFlagsPoint> fieldFlagsPoints;
        final Map<String, Map<Integer, LocalVarInfo>> localInfo;
        final Map<String, Boolean> fieldStaticness;

        InjectionClassVisitor(ClassVisitor cv, String className, Map<String, Map<Integer, LocalVarInfo>> localInfo,
                              Map<String, Boolean> fieldStaticness) {
            super(Opcodes.ASM9, cv);
            this.className = className;
            this.points = injectionPoints.get(className);
            this.fieldFlagsPoints = fieldFlags.get(className);
            this.localInfo = localInfo;
            this.fieldStaticness = fieldStaticness;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            List<InterfaceSetupPoint> setups = interfaceSetups.get(className);
            if (setups != null && !setups.isEmpty()) {
                List<String> ifaces = new ArrayList<>(Arrays.asList(interfaces));
                for (InterfaceSetupPoint setup : setups) {
                    for (String target : setup.targets) {
                        if (setup.operation == InterfaceOperation.ADD) {
                            if (!ifaces.contains(target)) ifaces.add(target);
                        } else {
                            ifaces.remove(target);
                        }
                    }
                }
                interfaces = ifaces.toArray(new String[0]);
            }
            super.visit(version, access, name, signature, superName, interfaces);
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            if (fieldFlagsPoints != null) {
                for (FieldFlagsPoint point : fieldFlagsPoints) {
                    if (!point.contains(name)) continue;
                    point.satisfied.add(name);
                    if (point.finalMode == FinalMode.NON_FINAL) {
                        access &= ~Opcodes.ACC_FINAL;
                    } else if (point.finalMode == FinalMode.FINAL) {
                        access |= Opcodes.ACC_FINAL;
                    }
                    switch (point.access) {
                        case PUBLIC:
                            access &= ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED);
                            access |= Opcodes.ACC_PUBLIC;
                            break;
                        case PROTECTED:
                            access &= ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PUBLIC);
                            access |= Opcodes.ACC_PROTECTED;
                            break;
                        case PRIVATE:
                            access &= ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED);
                            access |= Opcodes.ACC_PRIVATE;
                            break;
                        case PACKAGE_PRIVATE:
                            access &= ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE);
                            break;
                        case KEEP:
                        default:
                            break;
                    }
                }
            }
            return super.visitField(access, name, descriptor, signature, value);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
            MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
            if (points == null) return mv;
            Map<Integer, LocalVarInfo> methodLocals = localInfo.get(name + desc);
            for (InjectionPoint point : points) {
                if (Arrays.asList(point.inject.method()).contains(name) &&
                        (point.inject.descriptor().isEmpty() || point.inject.descriptor().equals(desc))) {
                    Logger.debug("Transforming " + name + desc +
                            ", handler: " + point.handlerClass + "." + point.handlerMethod, this);
                    point.satisfied = true;
                    mv = new InjectionMethodVisitor(mv, access, desc, point, className, methodLocals,
                            fieldStaticness);
                }
            }
            return mv;
        }

        @Override
        public void visitEnd() {
            if (points != null) {
                for (InjectionPoint point : points) {
                    if (point.satisfied) continue;
                    FailStrategy failStrategy = point.inject.failStrategy();
                    if (failStrategy.ordinal() > 0) {
                        new NoSuchMethodException("Couldn't find a method required to satisfy " + point)
                                .printStackTrace(Logger.STDOUT);
                        if (failStrategy == FailStrategy.HARD) System.exit(2);
                    }
                }
            }
            if (fieldFlagsPoints != null) {
                for (FieldFlagsPoint point : fieldFlagsPoints) {
                    for (String name : point.names) {
                        if (point.satisfied.contains(name)) continue;
                        if (point.failStrategy.ordinal() > 0) {
                            new NoSuchFieldException("Couldn't find field '" + name + "' required to satisfy " + point)
                                    .printStackTrace(Logger.STDOUT);
                            if (point.failStrategy == FailStrategy.HARD) System.exit(2);
                        }
                    }
                }
            }
            super.visitEnd();
        }
    }

    static class InjectionMethodVisitor extends MethodVisitor {
        final InjectionPoint injection;
        final int methodAccess;
        final String methodDesc, className;
        boolean hasReturned, inInjection;
        int localStoreCount, fieldStoreCount, invokeCount, localLoadCount, fieldLoadCount;
        final Set<Integer> initializedSlots = new HashSet<>();
        final Map<Integer, String> slotTypes = new HashMap<>();
        final Map<Integer, LocalVarInfo> slotInfo;
        final Map<String, Boolean> fieldStaticness;

        InjectionMethodVisitor(MethodVisitor mv, int access, String desc, InjectionPoint injection, String className,
                               Map<Integer, LocalVarInfo> slotInfo, Map<String, Boolean> fieldStaticness) {
            super(Opcodes.ASM9, mv);
            this.injection = injection;
            methodAccess = access;
            methodDesc = desc;
            this.className = className;
            this.slotInfo = slotInfo != null ? slotInfo : Collections.emptyMap();
            this.fieldStaticness = fieldStaticness;
        }

        @Override
        public void visitCode() {
            super.visitCode();
            initParameters();
            if (injection.inject.at() == At.HEAD) injectHelper();
        }

        @Override
        public void visitInsn(int opcode) {
            if (inInjection) {
                super.visitInsn(opcode);
                return;
            }
            if (injection.inject.at() == At.RETURN && isReturn(opcode)) {
                injectHelper();
                super.visitInsn(opcode);
                hasReturned = true;
            } else {
                super.visitInsn(opcode);
                if (isReturn(opcode)) hasReturned = true;
            }
        }

        @Override
        public void visitVarInsn(int opcode, int var) {
            if (inInjection) {
                super.visitVarInsn(opcode, var);
                return;
            }
            boolean isStore = opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE;
            boolean isLoad  = opcode >= Opcodes.ILOAD  && opcode <= Opcodes.ALOAD;
            if (isStore) {
                handleInjection(AdvancedAt.At.ASSIGN_LOCAL, localStoreCount,
                        adv -> adv.optional().isBlank() || var == Integer.parseInt(adv.optional().trim()),
                        () -> {
                            super.visitVarInsn(opcode, var);
                            initializedSlots.add(var);
                            slotTypes.put(var, storeType(opcode, var));
                        });
                localStoreCount++;
            } else if (isLoad) {
                handleInjection(AdvancedAt.At.FETCH_LOCAL, localLoadCount,
                        adv -> adv.optional().isBlank() || var == Integer.parseInt(adv.optional().trim()),
                        () -> super.visitVarInsn(opcode, var));
                localLoadCount++;
            } else {
                super.visitVarInsn(opcode, var);
            }
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            if (inInjection) {
                super.visitFieldInsn(opcode, owner, name, descriptor);
                return;
            }
            boolean isPut = opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC;
            boolean isGet = opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC;
            if (isPut) {
                handleInjection(AdvancedAt.At.ASSIGN_FIELD, fieldStoreCount,
                        adv -> adv.optional().isBlank() || name.equals(adv.optional().trim()),
                        () -> super.visitFieldInsn(opcode, owner, name, descriptor));
                fieldStoreCount++;
            } else if (isGet) {
                handleInjection(AdvancedAt.At.FETCH_FIELD, fieldLoadCount,
                        adv -> adv.optional().isBlank() || name.equals(adv.optional().trim()),
                        () -> super.visitFieldInsn(opcode, owner, name, descriptor));
                fieldLoadCount++;
            } else {
                super.visitFieldInsn(opcode, owner, name, descriptor);
            }
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            if (inInjection) {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                return;
            }
            if (opcode >= Opcodes.INVOKEVIRTUAL && opcode <= Opcodes.INVOKEDYNAMIC) {
                handleInjection(AdvancedAt.At.INVOKE, invokeCount,
                        adv -> adv.optional().isBlank() || matchesMethod(adv.optional().trim(), owner, name,
                                descriptor),
                        () -> super.visitMethodInsn(opcode, owner, name, descriptor, isInterface));
                invokeCount++;
            } else {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            }
        }

        @Override
        public void visitEnd() {
            if (injection.inject.at() == At.TAIL && !hasReturned) injectHelper();
            super.visitEnd();
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            super.visitMaxs(Math.max(maxStack, 10), Math.max(maxLocals, 102));
        }

        void initParameters() {
            boolean isStatic = (methodAccess & Opcodes.ACC_STATIC) != 0;
            int slot = 0;
            if (!isStatic) {
                initializedSlots.add(0);
                slotTypes.put(0, "L" + className + ";");
                slot = 1;
            }
            for (Type arg : Type.getArgumentTypes(methodDesc)) {
                initializedSlots.add(slot);
                slotTypes.put(slot, arg.getDescriptor());
                slot += arg.getSize();
            }
        }

        String storeType(int opcode, int var) {
            return switch (opcode) {
                case Opcodes.ISTORE -> "I";
                case Opcodes.LSTORE -> "J";
                case Opcodes.FSTORE -> "F";
                case Opcodes.DSTORE -> "D";
                case Opcodes.ASTORE -> {
                    LocalVarInfo info = slotInfo.get(var);
                    yield info != null ? info.descriptor() : "Ljava/lang/Object;";
                }
                default -> "?";
            };
        }

        void handleInjection(AdvancedAt.At type, int currentCount, Predicate<AdvancedAt> extraMatcher,
                             Runnable instruction) {
            processInjections(type, currentCount, extraMatcher, true);
            instruction.run();
            processInjections(type, currentCount, extraMatcher, false);
        }

        void processInjections(AdvancedAt.At type, int currentCount, Predicate<AdvancedAt> extraMatcher,
                               boolean before) {
            Shift targetShift = before ? Shift.BEFORE : Shift.AFTER;
            for (AdvancedAt adv : injection.inject.advancedAt()) {
                if (adv.at() == type && adv.shift() == targetShift) {
                    if ((adv.ordinal() == -1 || adv.ordinal() == currentCount) && extraMatcher.test(adv)) {
                        injectHelper();
                    }
                }
            }
        }

        boolean matchesMethod(String pattern, String owner, String name, String descriptor) {
            String[] parts = pattern.split(";");
            if (parts.length == 2) return owner.equals(parts[0]) && name.equals(parts[1]);
            return (owner + ";" + name + descriptor).equals(pattern);
        }

        boolean isReturn(int opcode) {
            return opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN;
        }

        void injectHelper() {
            if (inInjection) return;
            if (injection.inject.dumpLocals()) dumpLocals();
            inInjection = true;
            generateHelperCall(this, methodAccess, methodDesc, injection, className, fieldStaticness);
            inInjection = false;
        }

        void dumpLocals() {
            StringBuilder sb = new StringBuilder();
            sb.append("dumpLocals ").append(injection)
                    .append(" [").append(injection.inject.at()).append("] ")
                    .append(methodDesc).append(':');
            List<Integer> sorted = new ArrayList<>(initializedSlots);
            Collections.sort(sorted);
            if (sorted.isEmpty()) {
                sb.append(" <none>");
            } else {
                for (int slot : sorted) {
                    String type = slotTypes.get(slot);
                    LocalVarInfo info = slotInfo.get(slot);
                    sb.append("\n  slot ").append(slot).append(": ").append(type != null ? type : "?");
                    if (info != null) sb.append("  ").append(info.name());
                }
            }
            Logger.debug(sb.toString(), this);
        }
    }

    static void loadParam(MethodVisitor mv, boolean isStatic, String className, ParsedParameter param,
                          Map<String, Boolean> fieldStaticness) {
        Type paramType = param.type;
        if (param.nField != null) {
            NFieldData nf = param.nField;
            String fieldDesc = nf.typeDesc() != null ? nf.typeDesc() : paramType.getDescriptor();
            Type fieldType = Type.getType(fieldDesc);
            boolean fieldStatic = fieldStaticness.getOrDefault(nf.name(), false);
            if (!fieldStatic) {
                if (isStatic) {
                    mv.visitInsn(Opcodes.ACONST_NULL);
                } else {
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                }
            }
            mv.visitFieldInsn(fieldStatic ? Opcodes.GETSTATIC : Opcodes.GETFIELD, className, nf.name(), fieldDesc);
            convertType(mv, fieldType, paramType);
        } else if (param.nLocal != null) {
            NLocalData nl = param.nLocal;
            String localDesc = nl.typeDesc() != null ? nl.typeDesc() : paramType.getDescriptor();
            Type localType = Type.getType(localDesc);
            mv.visitVarInsn(localType.getOpcode(Opcodes.ILOAD), nl.index());
            convertType(mv, localType, paramType);
        }
    }

    static void convertType(MethodVisitor mv, Type from, Type to) {
        if (from.equals(to)) return;
        int fs = from.getSort(), ts = to.getSort();
        if (fs == Type.OBJECT || fs == Type.ARRAY) {
            if (ts == Type.OBJECT || ts == Type.ARRAY) {
                mv.visitTypeInsn(Opcodes.CHECKCAST, to.getInternalName());
            } else {
                unbox(mv, to);
            }
        } else if (ts == Type.OBJECT || ts == Type.ARRAY) {
            boxElement(mv, from);
            if (ts != Type.OBJECT) mv.visitTypeInsn(Opcodes.CHECKCAST, to.getInternalName());
        }
    }

    static void generateHelperCall(MethodVisitor mv, int access, String desc, InjectionPoint injection,
                                   String className, Map<String, Boolean> fieldStaticness) {
        if (!injection.inject.provideHelper()) {
            generateDirectCall(mv, access, injection, className, fieldStaticness);
            return;
        }

        boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
        Type returnType = Type.getReturnType(desc);
        boolean hasReturnValue = injection.inject.at() == At.RETURN && returnType != Type.VOID_TYPE;
        int returnLocal = 101;
        if (hasReturnValue) {
            mv.visitVarInsn(returnType.getOpcode(Opcodes.ISTORE), returnLocal);
        }

        mv.visitTypeInsn(Opcodes.NEW, "io/github/freehij/loader/util/InjectionHelper");
        mv.visitInsn(Opcodes.DUP);
        if (isStatic) {
            mv.visitInsn(Opcodes.ACONST_NULL);
        } else {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
        }
        mv.visitLdcInsn(Type.getObjectType(className));
        Type[] argTypes = Type.getArgumentTypes(desc);
        if (argTypes.length > 0 &&
                (injection.inject.argMode() == ArgMode.FETCH || injection.inject.argMode() == ArgMode.FETCH_APPLY)) {
            mv.visitIntInsn(Opcodes.BIPUSH, argTypes.length);
            mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
            int localIndex = isStatic ? 0 : 1;
            for (int i = 0; i < argTypes.length; i++) {
                mv.visitInsn(Opcodes.DUP);
                mv.visitIntInsn(Opcodes.BIPUSH, i);
                mv.visitVarInsn(argTypes[i].getOpcode(Opcodes.ILOAD), localIndex);
                boxElement(mv, argTypes[i]);
                mv.visitInsn(Opcodes.AASTORE);
                localIndex += argTypes[i].getSize();
            }
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
        }

        Local[] locals = injection.inject.locals();
        if (locals.length > 0) {
            mv.visitIntInsn(Opcodes.BIPUSH, locals.length);
            mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
            for (int i = 0; i < locals.length; i++) {
                Local local = locals[i];
                mv.visitInsn(Opcodes.DUP);
                mv.visitIntInsn(Opcodes.BIPUSH, i);
                Type localType = resolveLocalType(local);
                mv.visitVarInsn(localType.getOpcode(Opcodes.ILOAD), local.index());
                boxElement(mv, localType);
                mv.visitInsn(Opcodes.AASTORE);
            }
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
        }
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "io/github/freehij/loader/util/InjectionHelper",
                "<init>",
                "(Ljava/lang/Object;Ljava/lang/Class;[Ljava/lang/Object;[Ljava/lang/Object;)V",
                false);

        mv.visitVarInsn(Opcodes.ASTORE, 100);

        if (hasReturnValue) {
            mv.visitVarInsn(Opcodes.ALOAD, 100);
            mv.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), returnLocal);
            boxElement(mv, returnType);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "io/github/freehij/loader/util/InjectionHelper",
                    "setReturnValue",
                    "(Ljava/lang/Object;)V",
                    false);
        }

        mv.visitVarInsn(Opcodes.ALOAD, 100);
        List<Type> handlerTypes = new ArrayList<>();
        handlerTypes.add(Type.getObjectType("io/github/freehij/loader/util/InjectionHelper"));
        for (ParsedParameter param : injection.parameters) {
            if (param.nField == null && param.nLocal == null) continue;
            loadParam(mv, isStatic, className, param, fieldStaticness);
            handlerTypes.add(param.type);
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                injection.handlerClass,
                injection.handlerMethod,
                Type.getMethodDescriptor(Type.VOID_TYPE, handlerTypes.toArray(new Type[0])),
                false);

        if (argTypes.length > 0 && injection.inject.argMode() == ArgMode.FETCH_APPLY) {
            mv.visitVarInsn(Opcodes.ALOAD, 100);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "io/github/freehij/loader/util/InjectionHelper",
                    "getArgs",
                    "()[Ljava/lang/Object;",
                    false);
            int localIndex = isStatic ? 0 : 1;
            for (int i = 0; i < argTypes.length; i++) {
                Type argType = argTypes[i];
                mv.visitInsn(Opcodes.DUP);
                mv.visitIntInsn(Opcodes.BIPUSH, i);
                mv.visitInsn(Opcodes.AALOAD);
                if (argType.getSort() <= Type.DOUBLE) {
                    unbox(mv, argType);
                } else {
                    mv.visitTypeInsn(Opcodes.CHECKCAST, argType.getInternalName());
                }
                mv.visitVarInsn(argType.getOpcode(Opcodes.ISTORE), localIndex);
                localIndex += argType.getSize();
            }
            mv.visitInsn(Opcodes.POP);
        }

        if (injection.inject.modifyLocals() && locals.length > 0) {
            mv.visitVarInsn(Opcodes.ALOAD, 100);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "io/github/freehij/loader/util/InjectionHelper",
                    "getLocals",
                    "()[Ljava/lang/Object;",
                    false);
            for (int i = 0; i < locals.length; i++) {
                Local local = locals[i];
                Type localType = resolveLocalType(local);
                mv.visitInsn(Opcodes.DUP);
                mv.visitIntInsn(Opcodes.BIPUSH, i);
                mv.visitInsn(Opcodes.AALOAD);
                if (localType.getSort() <= Type.DOUBLE) {
                    unbox(mv, localType);
                } else {
                    mv.visitTypeInsn(Opcodes.CHECKCAST, localType.getInternalName());
                }
                mv.visitVarInsn(localType.getOpcode(Opcodes.ISTORE), local.index());
            }
            mv.visitInsn(Opcodes.POP);
        }

        Label continueLabel = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, 100);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "io/github/freehij/loader/util/InjectionHelper", "isCancelled", "()Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, continueLabel);

        if (returnType == Type.VOID_TYPE) {
            mv.visitInsn(Opcodes.RETURN);
        } else {
            mv.visitVarInsn(Opcodes.ALOAD, 100);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "io/github/freehij/loader/util/InjectionHelper", "getReturnValue", "()Ljava/lang/Object;", false);
            unbox(mv, returnType);
            mv.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
        }

        mv.visitLabel(continueLabel);
        mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        if (hasReturnValue) {
            mv.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), returnLocal);
        }
    }

    static Type resolveLocalType(Local local) {
        String str = local.type();
        if (!str.isEmpty()) {
            String s = str.replace('.', '/');
            if (s.length() == 1) return Type.getType(s);
            if (s.startsWith("[")) return Type.getType(s);
            if (s.startsWith("L") && s.endsWith(";")) return Type.getType(s);
            return Type.getObjectType(s);
        }
        Class<?> c = local.typeClass();
        if (c != NotSpecified.class) return Type.getType(c);
        throw new IllegalArgumentException("@Local at index " + local.index() + " requires type or typeClass");
    }

    static void generateDirectCall(MethodVisitor mv, int access, InjectionPoint injection,
                                   String className, Map<String, Boolean> fieldStaticness) {
        boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
        List<Type> paramTypes = new ArrayList<>();
        for (ParsedParameter param : injection.parameters) {
            loadParam(mv, isStatic, className, param, fieldStaticness);
            paramTypes.add(param.type);
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                injection.handlerClass,
                injection.handlerMethod,
                Type.getMethodDescriptor(Type.VOID_TYPE, paramTypes.toArray(new Type[0])),
                false);
    }

    static void boxElement(MethodVisitor mv, Type type) {
        switch (type.getSort()) {
            case Type.BOOLEAN: box(mv, "java/lang/Boolean", "(Z)Ljava/lang/Boolean;"); break;
            case Type.BYTE: box(mv, "java/lang/Byte", "(B)Ljava/lang/Byte;"); break;
            case Type.CHAR: box(mv, "java/lang/Character", "(C)Ljava/lang/Character;"); break;
            case Type.SHORT: box(mv, "java/lang/Short", "(S)Ljava/lang/Short;"); break;
            case Type.INT: box(mv, "java/lang/Integer", "(I)Ljava/lang/Integer;"); break;
            case Type.FLOAT: box(mv, "java/lang/Float", "(F)Ljava/lang/Float;"); break;
            case Type.LONG: box(mv, "java/lang/Long", "(J)Ljava/lang/Long;"); break;
            case Type.DOUBLE: box(mv, "java/lang/Double", "(D)Ljava/lang/Double;"); break;
        }
    }

    static void box(MethodVisitor mv, String owner, String descriptor) {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "valueOf", descriptor, false);
    }

    static void unbox(MethodVisitor mv, Type type) {
        int sort = type.getSort();
        if (sort >= Type.BOOLEAN && sort <= Type.DOUBLE) {
            String[] wrappers = {
                    "java/lang/Boolean", "java/lang/Byte", "java/lang/Character",
                    "java/lang/Short", "java/lang/Integer", "java/lang/Float",
                    "java/lang/Long", "java/lang/Double"
            };
            String[] methods = {"booleanValue", "byteValue", "charValue", "shortValue",
                    "intValue", "floatValue", "longValue", "doubleValue"};
            String[] descs = {"()Z", "()B", "()C", "()S", "()I", "()F", "()J", "()D"};
            String wrapper = wrappers[sort - 1];
            mv.visitTypeInsn(Opcodes.CHECKCAST, wrapper);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, wrapper, methods[sort - 1], descs[sort - 1], false);
        } else if (sort == Type.ARRAY || sort == Type.OBJECT) {
            mv.visitTypeInsn(Opcodes.CHECKCAST, type.getInternalName());
        }
    }
}