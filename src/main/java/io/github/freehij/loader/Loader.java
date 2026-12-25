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
import org.objectweb.asm.commons.AnalyzerAdapter;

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
        processFixers("PaperclipClassPathFixer", "VanillaServerClassPathFixer");
        if (hasClass("net.fabricmc.loader.impl.FabricLoaderImpl", "net.fabricmc.installer.Main")) {
            processFixers("KnotClassPathFixer", "KntFixr2");
        } else if (hasClass("net.neoforged.fml.startup.Client")) {
            processFixers("FancyMLClassPathFixer");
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

    static void processFixers(String... names) {
        for (String name : names) {
            processInjectionClass("io/github/freehij/injections/" + name, Thread.currentThread().getContextClassLoader());
        }
    }

    static boolean hasClass(String... names) {
        for (String name : names) {
            try {
                Class.forName(name);
                return true;
            } catch (ClassNotFoundException ignored) {}
        }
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
                if (isTarget) result = transformTarget(className, result, l);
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
                        access = withAccess(access, AccessMode.PUBLIC);
                    }
                    return super.visitMethod(access, name, desc, sig, ex);
                }
            }, 0);
            return cw.toByteArray();
        }

        static byte[] transformTarget(String className, byte[] buffer, ClassLoader loader) {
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
            ClassLookup lookup = new ClassLookup(className, buffer, loader);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            cr.accept(new InjectionClassVisitor(cw, className, localInfo, lookup), ClassReader.EXPAND_FRAMES);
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

    static class ClassLookup {
        record Info(List<String> parents, Map<String, Integer> fields) { }

        final String self;
        final byte[] selfBytes;
        final ClassLoader loader;
        final Map<String, Info> cache = new HashMap<>();

        ClassLookup(String self, byte[] selfBytes, ClassLoader loader) {
            this.self = self;
            this.selfBytes = selfBytes;
            this.loader = loader != null ? loader : ClassLoader.getSystemClassLoader();
        }

        Info info(String name) {
            return cache.computeIfAbsent(name, this::read);
        }

        Info read(String name) {
            List<String> parents = new ArrayList<>();
            Map<String, Integer> fields = new HashMap<>();
            for (InterfaceSetupPoint setup : interfaceSetups.getOrDefault(name, List.of())) {
                if (setup.operation == InterfaceOperation.ADD) Collections.addAll(parents, setup.targets);
            }
            try (InputStream in = name.equals(self) ? new ByteArrayInputStream(selfBytes)
                    : loader.getResourceAsStream(name + ".class")) {
                if (in != null) new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(int version, int access, String n, String sig, String superName,
                                      String[] interfaces) {
                        Collections.addAll(parents, interfaces);
                        if (superName != null) parents.add(superName);
                    }

                    @Override
                    public FieldVisitor visitField(int access, String n, String desc, String sig, Object value) {
                        fields.put(n + " " + desc, access);
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (IOException e) {
                e.printStackTrace(Logger.STDOUT);
            }
            return new Info(parents, fields);
        }

        Integer findField(String owner, String name, String desc) {
            Info info = info(owner);
            Integer access = info.fields.get(name + " " + desc);
            if (access != null && visible(owner, name, access)) return access;
            for (String parent : info.parents) {
                Integer inherited = findField(parent, name, desc);
                if (inherited != null) return inherited;
            }
            return null;
        }

        boolean visible(String owner, String name, int access) {
            if (owner.equals(self)) return true;
            for (FieldFlagsPoint point : fieldFlags.getOrDefault(owner, List.of())) {
                if (point.contains(name)) access = withAccess(access, point.access);
            }
            if ((access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0) return true;
            return (access & Opcodes.ACC_PRIVATE) == 0 && owner.substring(0, owner.lastIndexOf('/') + 1)
                    .equals(self.substring(0, self.lastIndexOf('/') + 1));
        }

        boolean assignable(String from, String to) {
            if (from.equals(to) || to.equals("java/lang/Object")) return true;
            if (from.startsWith("[")) {
                if (to.equals("java/lang/Cloneable") || to.equals("java/io/Serializable")) return true;
                if (!to.startsWith("[")) return false;
                Type f = Type.getType(from.substring(1)), t = Type.getType(to.substring(1));
                if (f.getSort() < Type.ARRAY || t.getSort() < Type.ARRAY) return f.equals(t);
                return assignable(f.getInternalName(), t.getInternalName());
            }
            for (String parent : info(from).parents) {
                if (assignable(parent, to)) return true;
            }
            return false;
        }

        boolean hasLocal(List<Object> locals, int index, Type wanted) {
            if (locals == null || index < 0 || index >= locals.size()) return false;
            Object value = locals.get(index);
            return switch (wanted.getSort()) {
                case Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT -> Opcodes.INTEGER.equals(value);
                case Type.FLOAT -> Opcodes.FLOAT.equals(value);
                case Type.LONG -> Opcodes.LONG.equals(value);
                case Type.DOUBLE -> Opcodes.DOUBLE.equals(value);
                default -> Opcodes.NULL.equals(value)
                        || value instanceof String type && assignable(type, wanted.getInternalName());
            };
        }
    }

    static class InjectionClassVisitor extends ClassVisitor {
        final String className;
        final List<InjectionPoint> points;
        final List<FieldFlagsPoint> fieldFlagsPoints;
        final Map<String, Map<Integer, LocalVarInfo>> localInfo;
        final ClassLookup lookup;

        InjectionClassVisitor(ClassVisitor cv, String className, Map<String, Map<Integer, LocalVarInfo>> localInfo,
                              ClassLookup lookup) {
            super(Opcodes.ASM9, cv);
            this.className = className;
            this.points = injectionPoints.get(className);
            this.fieldFlagsPoints = fieldFlags.get(className);
            this.localInfo = localInfo;
            this.lookup = lookup;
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
                    access = withAccess(access, point.access);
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
                    AnalyzerAdapter analyzer = new AnalyzerAdapter(className, access, name, desc, mv);
                    mv = new InjectionMethodVisitor(analyzer, access, desc, point, className, methodLocals, lookup);
                }
            }
            return mv;
        }

        @Override
        public void visitEnd() {
            if (points != null) {
                for (InjectionPoint point : points) {
                    if (point.satisfied) continue;
                    fail(point.inject.failStrategy(),
                            new NoSuchMethodException("Couldn't find a method required to satisfy " + point));
                }
            }
            if (fieldFlagsPoints != null) {
                for (FieldFlagsPoint point : fieldFlagsPoints) {
                    for (String name : point.names) {
                        if (point.satisfied.contains(name)) continue;
                        fail(point.failStrategy, new NoSuchFieldException(
                                "Couldn't find field '" + name + "' required to satisfy " + point));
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
        final AnalyzerAdapter analyzer;
        final ClassLookup lookup;

        InjectionMethodVisitor(AnalyzerAdapter mv, int access, String desc, InjectionPoint injection, String className,
                               Map<Integer, LocalVarInfo> slotInfo, ClassLookup lookup) {
            super(Opcodes.ASM9, mv);
            this.injection = injection;
            methodAccess = access;
            methodDesc = desc;
            this.className = className;
            this.slotInfo = slotInfo != null ? slotInfo : Collections.emptyMap();
            analyzer = mv;
            this.lookup = lookup;
        }

        @Override
        public void visitCode() {
            super.visitCode();
            initParameters();
            if (injection.inject.at() == At.HEAD) injectHelper();
        }

        @Override
        public void visitInsn(int opcode) {
            boolean returning = !inInjection && isReturn(opcode);
            if (returning && injection.inject.at() == At.RETURN) injectHelper();
            super.visitInsn(opcode);
            if (returning) hasReturned = true;
        }

        @Override
        public void visitVarInsn(int opcode, int var) {
            if (inInjection || opcode == Opcodes.RET) {
                super.visitVarInsn(opcode, var);
                return;
            }
            boolean isStore = opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE;
            if (isStore) {
                handleInjection(AdvancedAt.At.ASSIGN_LOCAL, localStoreCount,
                        adv -> adv.optional().isBlank() || var == Integer.parseInt(adv.optional().trim()),
                        () -> {
                            super.visitVarInsn(opcode, var);
                            initializedSlots.add(var);
                            slotTypes.put(var, storeType(opcode, var));
                        });
                localStoreCount++;
            } else {
                handleInjection(AdvancedAt.At.FETCH_LOCAL, localLoadCount++,
                        adv -> adv.optional().isBlank() || var == Integer.parseInt(adv.optional().trim()),
                        () -> super.visitVarInsn(opcode, var));
            }
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            if (inInjection) {
                super.visitFieldInsn(opcode, owner, name, descriptor);
                return;
            }
            boolean isPut = opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC;
            handleInjection(isPut ? AdvancedAt.At.ASSIGN_FIELD : AdvancedAt.At.FETCH_FIELD,
                    isPut ? fieldStoreCount++ : fieldLoadCount++,
                    adv -> adv.optional().isBlank() || name.equals(adv.optional().trim()),
                    () -> super.visitFieldInsn(opcode, owner, name, descriptor));
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            if (inInjection) {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                return;
            }
            handleInjection(AdvancedAt.At.INVOKE, invokeCount++,
                    adv -> adv.optional().isBlank() || matchesMethod(adv.optional().trim(), owner, name, descriptor),
                    () -> super.visitMethodInsn(opcode, owner, name, descriptor, isInterface));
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
            List<Object> locals = analyzer.locals == null ? null : new ArrayList<>(analyzer.locals);
            List<Object> stack = analyzer.stack == null ? null : new ArrayList<>(analyzer.stack);
            generateHelperCall(this, methodAccess, methodDesc, injection, lookup, locals, stack);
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

    static void loadParam(MethodVisitor mv, boolean isStatic, InjectionPoint injection, ParsedParameter param,
                          ClassLookup lookup, List<Object> locals) {
        Type paramType = param.type;
        if (param.nField != null) {
            NFieldData nf = param.nField;
            String fieldDesc = nf.typeDesc() != null ? nf.typeDesc() : paramType.getDescriptor();
            Type fieldType = Type.getType(fieldDesc);
            Integer access = lookup.findField(lookup.self, nf.name(), fieldDesc);
            boolean fieldStatic = access != null && (access & Opcodes.ACC_STATIC) != 0;
            boolean noThis = isStatic || locals != null && !locals.isEmpty()
                    && Opcodes.UNINITIALIZED_THIS.equals(locals.get(0));
            if (access == null || !fieldStatic && noThis) {
                loadMissing(mv, paramType, nf.failStrategy(), "field '" + nf.name() + "' " + fieldDesc, injection);
                return;
            }
            if (!fieldStatic) mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(fieldStatic ? Opcodes.GETSTATIC : Opcodes.GETFIELD, lookup.self, nf.name(), fieldDesc);
            convertType(mv, fieldType, paramType);
        } else if (param.nLocal != null) {
            NLocalData nl = param.nLocal;
            String localDesc = nl.typeDesc() != null ? nl.typeDesc() : paramType.getDescriptor();
            Type localType = Type.getType(localDesc);
            if (!lookup.hasLocal(locals, nl.index(), localType)) {
                loadMissing(mv, paramType, nl.failStrategy(), "local " + nl.index() + " " + localDesc, injection);
                return;
            }
            mv.visitVarInsn(localType.getOpcode(Opcodes.ILOAD), nl.index());
            convertType(mv, localType, paramType);
        }
    }

    static void loadMissing(MethodVisitor mv, Type type, FailStrategy failStrategy, String what,
                            InjectionPoint injection) {
        fail(failStrategy, new IllegalStateException("Couldn't retrieve " + what + " for " + injection));
        mv.visitInsn(switch (type.getSort()) {
            case Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT -> Opcodes.ICONST_0;
            case Type.FLOAT -> Opcodes.FCONST_0;
            case Type.LONG -> Opcodes.LCONST_0;
            case Type.DOUBLE -> Opcodes.DCONST_0;
            default -> Opcodes.ACONST_NULL;
        });
    }

    static void fail(FailStrategy failStrategy, Exception e) {
        if (failStrategy.ordinal() == 0) return;
        e.printStackTrace(Logger.STDOUT);
        if (failStrategy == FailStrategy.HARD) System.exit(2);
    }

    static int withAccess(int access, AccessMode mode) {
        if (mode == AccessMode.KEEP) return access;
        return access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE) | switch (mode) {
            case PUBLIC -> Opcodes.ACC_PUBLIC;
            case PROTECTED -> Opcodes.ACC_PROTECTED;
            case PRIVATE -> Opcodes.ACC_PRIVATE;
            default -> 0;
        };
    }

    static Object[] toFrame(List<Object> slots) {
        List<Object> result = new ArrayList<>();
        for (int i = 0; i < slots.size(); i++) {
            Object value = slots.get(i);
            result.add(value);
            if (Opcodes.LONG.equals(value) || Opcodes.DOUBLE.equals(value)) i++;
        }
        return result.toArray();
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
                                   ClassLookup lookup, List<Object> frameLocals, List<Object> stack) {
        if (!injection.inject.provideHelper()) {
            generateDirectCall(mv, access, injection, lookup, frameLocals);
            return;
        }

        String className = lookup.self;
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
            loadParam(mv, isStatic, injection, param, lookup, frameLocals);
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
                unbox(mv, argType);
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
                unbox(mv, localType);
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
        if (frameLocals != null) {
            Object[] restoredLocals = toFrame(frameLocals);
            Object[] restoredStack = toFrame(hasReturnValue
                    ? stack.subList(0, stack.size() - returnType.getSize()) : stack);
            mv.visitFrame(Opcodes.F_NEW, restoredLocals.length, restoredLocals, restoredStack.length, restoredStack);
        }
        if (hasReturnValue) {
            mv.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), returnLocal);
        }
    }

    static Type resolveLocalType(Local local) {
        String str = local.type();
        if (!str.isEmpty()) {
            String s = str.replace('.', '/');
            boolean isDescriptor = s.length() == 1 || s.startsWith("[") || s.startsWith("L") && s.endsWith(";");
            return isDescriptor ? Type.getType(s) : Type.getObjectType(s);
        }
        Class<?> c = local.typeClass();
        if (c != NotSpecified.class) return Type.getType(c);
        throw new IllegalArgumentException("@Local at index " + local.index() + " requires type or typeClass");
    }

    static void generateDirectCall(MethodVisitor mv, int access, InjectionPoint injection,
                                   ClassLookup lookup, List<Object> locals) {
        boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
        List<Type> paramTypes = new ArrayList<>();
        for (ParsedParameter param : injection.parameters) {
            loadParam(mv, isStatic, injection, param, lookup, locals);
            paramTypes.add(param.type);
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                injection.handlerClass,
                injection.handlerMethod,
                Type.getMethodDescriptor(Type.VOID_TYPE, paramTypes.toArray(new Type[0])),
                false);
    }

    static String wrapperOf(Type type) {
        int sort = type.getSort();
        if (sort < Type.BOOLEAN || sort > Type.DOUBLE) return null;
        return "java/lang/" + new String[]{"Boolean", "Character", "Byte", "Short",
                "Integer", "Float", "Long", "Double"}[sort - 1];
    }

    static void boxElement(MethodVisitor mv, Type type) {
        String wrapper = wrapperOf(type);
        if (wrapper == null) return;
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, wrapper, "valueOf",
                "(" + type.getDescriptor() + ")L" + wrapper + ";", false);
    }

    static void unbox(MethodVisitor mv, Type type) {
        String wrapper = wrapperOf(type);
        mv.visitTypeInsn(Opcodes.CHECKCAST, wrapper != null ? wrapper : type.getInternalName());
        if (wrapper == null) return;
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, wrapper, type.getClassName() + "Value",
                "()" + type.getDescriptor(), false);
    }
}