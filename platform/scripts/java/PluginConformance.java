import java.io.DataInputStream;
import java.io.ByteArrayInputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OrgAuth插件契约自检（P4）。
 *
 * <p>只用 JDK 自带 API：{@link JarFile} + class 文件常量池/接口表扫描，不引入 ASM。
 * 检查项与平台 {@code orgauth-plugin-host} 的加载前校验对齐，并额外验证 SPI 实现。</p>
 *
 * <p>退出码：0 = 五项全部通过；5 = 至少一项不通过（或参数错误）。</p>
 *
 * <p>用法：{@code java PluginConformance.java -Jar <plugin.jar> [-Manifest <manifest.json>]
 * [-Contract <平台版本，如 1.0>]}</p>
 */
public final class PluginConformance {

    private static final String REST_CONTROLLER =
            "Lorg/springframework/web/bind/annotation/RestController;";
    private static final String CONTROLLER =
            "Lorg/springframework/stereotype/Controller;";
    private static final Pattern INTERNAL_PACKAGE =
            Pattern.compile("(?:^|/)(?:infra|domain)/");
    private static final Pattern DDL = Pattern.compile(
            "(?i)\\b(CREATE|ALTER|DROP|TRUNCATE)\\s+(TABLE|INDEX|SCHEMA|DATABASE|SEQUENCE|VIEW)\\b");
    private static final Pattern ID_PATTERN =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern VERSION_PATTERN = Pattern.compile("\\d+(\\.\\d+)*");
    private static final Pattern CLASS_NAME_PATTERN =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+");

    private static final String SPI_PREFIX = "com/orgauth/spi/";
    private static final Map<String, String> KNOWN_SPI = new LinkedHashMap<>();
    static {
        KNOWN_SPI.put(SPI_PREFIX + "ScopeResolver", "ScopeResolver");
        KNOWN_SPI.put(SPI_PREFIX + "SubjectResolver", "SubjectResolver");
        KNOWN_SPI.put(SPI_PREFIX + "ApproverResolver", "ApproverResolver");
        KNOWN_SPI.put(SPI_PREFIX + "ConditionEvaluator", "ConditionEvaluator");
    }

    private static final long MAX_ENTRY_BYTES = 8L * 1024 * 1024;

    private PluginConformance() {
    }

    public static void main(String[] args) {
        try {
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true,
                    StandardCharsets.UTF_8));
        } catch (RuntimeException ignored) {
            // 保持默认 stdout；不影响检查结果。
        }

        Path jar = null;
        Path manifest = null;
        String contract = "1.0";
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "-Jar", "--jar" -> {
                        requireValue(args, i, args[i]);
                        jar = Paths.get(args[++i]);
                    }
                    case "-Manifest", "--manifest" -> {
                        requireValue(args, i, args[i]);
                        manifest = Paths.get(args[++i]);
                    }
                    case "-Contract", "--contract" -> {
                        requireValue(args, i, args[i]);
                        contract = args[++i].trim();
                    }
                    case "-h", "--help" -> {
                        usage();
                        return;
                    }
                    default -> {
                        System.out.println("未知参数：" + args[i]);
                        usage();
                        System.exit(5);
                        return;
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            System.out.println(e.getMessage());
            usage();
            System.exit(5);
            return;
        }

        if (jar == null) {
            usage();
            System.exit(5);
            return;
        }
        jar = jar.toAbsolutePath().normalize();
        if (manifest != null) {
            manifest = manifest.toAbsolutePath().normalize();
        }
        if (!Files.isRegularFile(jar)) {
            System.out.println("[FAIL] 1. 插件 jar 存在性：找不到 " + jar);
            System.out.println();
            System.out.println("结果：通过 0/5，退出码 5");
            System.exit(5);
            return;
        }

        Path manifestPath = resolveManifestPath(jar, manifest);

        System.out.println("OrgAuth插件契约自检 v1.0");
        System.out.println("插件 jar  ：" + jar);
        System.out.println("manifest  ：" + manifestPath);
        System.out.println("平台契约  ：" + contract);
        System.out.println();

        JarScan scan;
        try {
            scan = scanJar(jar);
        } catch (IOException e) {
            System.out.println("[FAIL] 读取插件 jar 失败：" + e.getMessage());
            System.out.println();
            System.out.println("结果：通过 0/5，退出码 5");
            System.exit(5);
            return;
        }

        ManifestResult mr = readManifest(manifestPath);
        List<Check> checks = new ArrayList<>();
        checks.add(checkManifest(mr, contract));
        checks.add(checkController(scan));
        checks.add(checkInternalPackages(scan));
        checks.add(checkDdl(scan));
        checks.add(checkSpi(scan, mr));

        int passed = 0;
        for (Check check : checks) {
            if (check.pass) {
                passed++;
            }
            System.out.printf("[%s] %d. %s%n", check.pass ? "PASS" : "FAIL", check.index, check.title);
            for (String note : check.notes) {
                System.out.println("      - " + note);
            }
        }

        boolean allPass = passed == checks.size();
        System.out.println();
        System.out.println("结果：通过 " + passed + "/" + checks.size()
                + "，退出码 " + (allPass ? 0 : 5));
        System.exit(allPass ? 0 : 5);
    }

    private static void usage() {
        System.out.println("用法：plugin-conformance.ps1 -Jar <plugin.jar> [-Manifest <manifest.json>]");
        System.out.println("      [-Contract <平台 SPI 契约版本，默认 1.0>]");
        System.out.println("退出码：0 通过；5 不通过。");
    }

    private static void requireValue(String[] args, int index, String option) {
        if (index + 1 >= args.length || args[index + 1].isBlank()) {
            throw new IllegalArgumentException("参数 " + option + " 缺少值");
        }
    }

    // ---------------------------------------------------------------- checks

    private static Check checkManifest(ManifestResult mr, String platformContract) {
        Check check = new Check(1, "manifest.json 存在、字段齐全、spiContract 主版本匹配");
        if (mr.error != null) {
            check.fail(mr.error);
            return check;
        }
        Map<String, Object> root = mr.root;
        String id = text(root, "id");
        String version = text(root, "version");
        String spiContract = text(root, "spiContract");

        if (id == null) {
            check.fail("缺少必填字段 id（字符串）");
        } else if (!ID_PATTERN.matcher(id).matches()) {
            check.fail("id 不合法（只允许字母/数字/._-，长度 1-64）：" + id);
        }
        if (version == null) {
            check.fail("缺少必填字段 version（字符串）");
        } else if (!VERSION_PATTERN.matcher(version).matches()) {
            check.fail("version 必须是数字点分版本（如 1.0.0）：" + version);
        }
        if (spiContract == null) {
            check.fail("缺少必填字段 spiContract（字符串）");
        } else if (!VERSION_PATTERN.matcher(spiContract).matches()) {
            check.fail("spiContract 必须是数字点分版本（如 1.0）：" + spiContract);
        } else {
            int declared = majorOf(spiContract);
            int platform = majorOf(platformContract);
            if (platform < 0) {
                check.fail("平台契约版本参数非法：" + platformContract);
            } else if (declared != platform) {
                check.fail("契约主版本不匹配：插件 spiContract=" + spiContract
                        + "（主版本 " + declared + "），平台=" + platformContract
                        + "（主版本 " + platform + "）");
            } else {
                check.note("spiContract=" + spiContract + "，与平台主版本 " + platform + " 一致");
            }
        }

        String vendor = text(root, "vendor");
        String description = text(root, "description");
        if (vendor == null) {
            check.note("建议补充 vendor（平台可省略，但排障日志会缺供应商标识）");
        }
        if (description == null) {
            check.note("建议补充 description（平台可省略）");
        }
        Object enabled = root.get("enabled");
        if (enabled != null && !(enabled instanceof Boolean)) {
            check.fail("enabled 必须是布尔值 true/false");
        }
        Object branding = root.get("branding");
        if (branding != null) {
            if (!(branding instanceof Map<?, ?> brandingMap)) {
                check.fail("branding 必须是 {字段: 字符串} 对象");
            } else {
                for (Map.Entry<?, ?> entry : brandingMap.entrySet()) {
                    if (!(entry.getValue() instanceof String)) {
                        check.fail("branding." + entry.getKey() + " 必须是字符串");
                    }
                }
            }
        }
        List<String> implementations = implementations(root);
        if (root.containsKey("implementations") && implementations == null) {
            check.fail("implementations 必须是字符串数组（全限定类名）");
        }
        return check;
    }

    private static Check checkController(JarScan scan) {
        Check check = new Check(2, "禁止 Controller 注解（@RestController / @Controller）");
        for (ClassInfo ci : scan.classes) {
            for (String constant : ci.constants) {
                if (constant.contains(REST_CONTROLLER)) {
                    check.fail("类 " + display(ci) + " 标注/引用了 @RestController（" + constant + "）");
                    break;
                }
                if (constant.contains(CONTROLLER)) {
                    check.fail("类 " + display(ci) + " 标注/引用了 @Controller（" + constant + "）");
                    break;
                }
            }
        }
        return check;
    }

    private static Check checkInternalPackages(JarScan scan) {
        Check check = new Check(3, "禁止引用平台内部包 **.infra.. / **.domain..");
        for (ClassInfo ci : scan.classes) {
            for (String constant : ci.constants) {
                Matcher matcher = INTERNAL_PACKAGE.matcher(constant);
                if (matcher.find()) {
                    check.fail("类 " + display(ci) + " 引用了内部包：" + constant);
                    break;
                }
            }
        }
        return check;
    }

    private static Check checkDdl(JarScan scan) {
        Check check = new Check(4, "禁止 DDL（CREATE/ALTER/DROP/TRUNCATE ...）");
        for (ClassInfo ci : scan.classes) {
            for (String constant : ci.constants) {
                Matcher matcher = DDL.matcher(constant);
                if (matcher.find()) {
                    check.fail("类 " + display(ci) + " 含 DDL 字符串："
                            + matcher.group().replaceAll("\\s+", " "));
                    break;
                }
            }
        }
        for (TextResource resource : scan.resources) {
            Matcher matcher = DDL.matcher(resource.text);
            if (matcher.find()) {
                check.fail("资源 " + resource.name + " 含 DDL："
                        + matcher.group().replaceAll("\\s+", " "));
            }
        }
        return check;
    }

    private static Check checkSpi(JarScan scan, ManifestResult mr) {
        Check check = new Check(5, "至少实现一个 com.orgauth.spi 接口");
        List<String> found = new ArrayList<>();
        for (ClassInfo ci : scan.classes) {
            String spi = findSpiInterface(ci, scan.byName, new LinkedHashSet<>());
            if (spi != null) {
                String label = display(ci) + " → " + spi;
                if (!KNOWN_SPI.containsKey(spi)) {
                    label += "（不在平台四个扩展点内，注册后可能不生效）";
                }
                found.add(label);
            }
        }
        for (String implementation : found) {
            check.note("发现 SPI 实现：" + implementation);
        }
        if (found.isEmpty()) {
            check.fail("jar 内没有任何类实现 " + SPI_PREFIX.replace('/', '.') + " 下的接口");
        }

        if (mr.root != null) {
            List<String> declared = implementations(mr.root);
            if (declared != null) {
                for (String className : declared) {
                    String entryName = className.replace('.', '/') + ".class";
                    if (!scan.entryNames.contains(entryName)) {
                        check.fail("manifest.implementations 声明的类不在 jar 内：" + className);
                        continue;
                    }
                    ClassInfo ci = scan.byName.get(className.replace('.', '/'));
                    if (ci == null) {
                        check.fail("无法解析声明实现类的字节码：" + className);
                    } else {
                        String spi = findSpiInterface(ci, scan.byName, new LinkedHashSet<>());
                        if (spi == null) {
                            check.fail("manifest.implementations 声明的类未实现 SPI 接口：" + className);
                        }
                    }
                }
            }
        }
        return check;
    }

    // -------------------------------------------------------------- manifest

    private static final class ManifestResult {
        final Map<String, Object> root;
        final String error;

        ManifestResult(Map<String, Object> root, String error) {
            this.root = root;
            this.error = error;
        }
    }

    /**
     * manifest 查找顺序：显式 -Manifest → jar 同目录 → Maven 的 target/ 上一级工程根目录。
     * 最后一条是为了让 {@code -Jar target/plugin.jar} 无需再传 -Manifest。
     */
    private static Path resolveManifestPath(Path jar, Path explicit) {
        if (explicit != null) {
            return explicit;
        }
        Path sibling = jar.resolveSibling("manifest.json");
        if (Files.isRegularFile(sibling)) {
            return sibling;
        }
        Path parent = jar.getParent();
        if (parent != null && "target".equalsIgnoreCase(
                parent.getFileName() == null ? "" : parent.getFileName().toString())) {
            Path projectRoot = parent.getParent();
            if (projectRoot != null) {
                Path fallback = projectRoot.resolve("manifest.json");
                if (Files.isRegularFile(fallback)) {
                    return fallback;
                }
            }
        }
        return sibling;
    }

    private static ManifestResult readManifest(Path path) {
        if (!Files.isRegularFile(path)) {
            return new ManifestResult(null, "manifest.json 不存在：" + path);
        }
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            if (!json.isEmpty() && json.charAt(0) == '\uFEFF') {
                json = json.substring(1);
            }
            Object parsed = Json.parse(json);
            if (!(parsed instanceof Map<?, ?> map)) {
                return new ManifestResult(null, "manifest.json 顶层必须是 JSON 对象");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> root = (Map<String, Object>) map;
            return new ManifestResult(root, null);
        } catch (IOException | RuntimeException e) {
            return new ManifestResult(null, "无法解析 manifest.json：" + e.getMessage());
        }
    }

    private static String text(Map<String, Object> root, String key) {
        Object value = root.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            return null;
        }
        return text.trim();
    }

    private static List<String> implementations(Map<String, Object> root) {
        if (!root.containsKey("implementations")) {
            return List.of();
        }
        Object node = root.get("implementations");
        if (!(node instanceof List<?> list)) {
            return null;
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String className)
                    || !CLASS_NAME_PATTERN.matcher(className).matches()) {
                return null;
            }
            result.add(className);
        }
        return result;
    }

    private static int majorOf(String version) {
        if (version == null || version.isBlank()) {
            return -1;
        }
        String trimmed = version.trim();
        int dot = trimmed.indexOf('.');
        String major = dot < 0 ? trimmed : trimmed.substring(0, dot);
        try {
            return Integer.parseInt(major);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ scan

    private static JarScan scanJar(Path jarPath) throws IOException {
        JarScan scan = new JarScan();
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                scan.entryNames.add(entry.getName());
                if (entry.getName().endsWith(".class")) {
                    ClassInfo ci = readClass(entry.getName(), readBytes(jar, entry));
                    scan.classes.add(ci);
                    if (!ci.name.isEmpty()) {
                        scan.byName.put(ci.name, ci);
                    }
                } else if (entry.getName().toLowerCase().endsWith(".sql")
                        || entry.getName().toLowerCase().endsWith(".ddl")) {
                    scan.resources.add(new TextResource(entry.getName(),
                            new String(readBytes(jar, entry), StandardCharsets.UTF_8)));
                }
            }
        }
        return scan;
    }

    private static byte[] readBytes(JarFile jar, JarEntry entry) throws IOException {
        if (entry.getSize() > MAX_ENTRY_BYTES) {
            throw new IOException("条目过大（" + entry.getSize() + " bytes）：" + entry.getName());
        }
        try (InputStream in = jar.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    private static final class JarScan {
        final Set<String> entryNames = new LinkedHashSet<>();
        final List<ClassInfo> classes = new ArrayList<>();
        final Map<String, ClassInfo> byName = new LinkedHashMap<>();
        final List<TextResource> resources = new ArrayList<>();
    }

    private static final class TextResource {
        final String name;
        final String text;

        TextResource(String name, String text) {
            this.name = name;
            this.text = text;
        }
    }

    private static final class ClassInfo {
        final String entryName;
        final List<String> constants = new ArrayList<>();
        final List<String> interfaces = new ArrayList<>();
        String name = "";
        String superName = "";
        boolean parsed;

        ClassInfo(String entryName) {
            this.entryName = entryName;
        }
    }

    private static String display(ClassInfo ci) {
        return ci.name.isEmpty() ? ci.entryName : ci.name.replace('/', '.');
    }

    private static String findSpiInterface(ClassInfo ci, Map<String, ClassInfo> byName,
            Set<String> visited) {
        if (ci == null || ci.name.isEmpty() || !visited.add(ci.name)) {
            return null;
        }
        for (String itf : ci.interfaces) {
            if (isSpiInterface(itf)) {
                return itf;
            }
            ClassInfo parent = byName.get(itf);
            String found = findSpiInterface(parent, byName, visited);
            if (found != null) {
                return found;
            }
        }
        return findSpiInterface(byName.get(ci.superName), byName, visited);
    }

    private static boolean isSpiInterface(String name) {
        return name.startsWith(SPI_PREFIX) && !name.equals(SPI_PREFIX + "SpiExtension");
    }

    /**
     * 解析 class 文件常量池与 interfaces 表（JVMS §4.1）。不依赖 ASM。
     * 解析失败时保留已读到的常量，{@code parsed=false}。
     */
    private static ClassInfo readClass(String entryName, byte[] bytes) {
        ClassInfo ci = new ClassInfo(entryName);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != 0xCAFEBABE) {
                return ci;
            }
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            int count = in.readUnsignedShort();
            String[] utf8 = new String[count];
            int[] classNameIndex = new int[count];
            for (int index = 1; index < count; index++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> { // CONSTANT_Utf8
                        int length = in.readUnsignedShort();
                        String value = new String(in.readNBytes(length), StandardCharsets.UTF_8);
                        utf8[index] = value;
                        ci.constants.add(value);
                    }
                    case 7 -> classNameIndex[index] = in.readUnsignedShort(); // Class
                    case 8, 16, 19, 20 -> in.skipNBytes(2); // String / MethodType / Module / Package
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                    case 5, 6 -> { // Long / Double 占两个槽位
                        in.skipNBytes(8);
                        index++;
                    }
                    case 15 -> in.skipNBytes(3); // MethodHandle
                    default -> {
                        return ci;
                    }
                }
            }
            in.readUnsignedShort(); // access_flags
            int thisClass = in.readUnsignedShort();
            int superClass = in.readUnsignedShort();
            ci.name = className(classNameIndex, utf8, thisClass);
            ci.superName = className(classNameIndex, utf8, superClass);
            int interfaceCount = in.readUnsignedShort();
            for (int i = 0; i < interfaceCount; i++) {
                String itf = className(classNameIndex, utf8, in.readUnsignedShort());
                if (!itf.isEmpty()) {
                    ci.interfaces.add(itf);
                }
            }
            ci.parsed = true;
        } catch (IOException e) {
            // 损坏的 class 由平台类加载阶段给出更明确的错误；这里不虚构结论。
        }
        return ci;
    }

    private static String className(int[] classNameIndex, String[] utf8, int index) {
        if (index <= 0 || index >= classNameIndex.length) {
            return "";
        }
        int nameIndex = classNameIndex[index];
        if (nameIndex <= 0 || nameIndex >= utf8.length || utf8[nameIndex] == null) {
            return "";
        }
        return utf8[nameIndex];
    }

    // ------------------------------------------------------------------ json

    private static final class JsonException extends RuntimeException {
        JsonException(String message) {
            super(message);
        }
    }

    /** 极简 JSON 解析器：只覆盖 manifest.json 需要的 object/array/string/bool/null/number。 */
    private static final class Json {
        static Object parse(String source) {
            Parser parser = new Parser(source);
            parser.ws();
            Object value = parser.value();
            parser.ws();
            if (parser.pos != source.length()) {
                throw new JsonException("JSON 末尾存在多余内容（位置 " + parser.pos + "）");
            }
            return value;
        }

        private static final class Parser {
            private final String source;
            private int pos;

            Parser(String source) {
                this.source = source;
            }

            void ws() {
                while (pos < source.length() && Character.isWhitespace(source.charAt(pos))) {
                    pos++;
                }
            }

            char peek() {
                if (pos >= source.length()) {
                    throw new JsonException("JSON 意外结束");
                }
                return source.charAt(pos);
            }

            void expect(char expected) {
                if (peek() != expected) {
                    throw new JsonException("位置 " + pos + " 期望 '" + expected + "'，实际 '"
                            + peek() + "'");
                }
                pos++;
            }

            Object value() {
                ws();
                char c = peek();
                if (c == '{') {
                    return object();
                }
                if (c == '[') {
                    return array();
                }
                if (c == '"') {
                    return string();
                }
                if (source.startsWith("true", pos)) {
                    pos += 4;
                    return Boolean.TRUE;
                }
                if (source.startsWith("false", pos)) {
                    pos += 5;
                    return Boolean.FALSE;
                }
                if (source.startsWith("null", pos)) {
                    pos += 4;
                    return null;
                }
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return number();
                }
                throw new JsonException("位置 " + pos + " 出现非法字符 '" + c + "'");
            }

            Map<String, Object> object() {
                expect('{');
                Map<String, Object> result = new LinkedHashMap<>();
                ws();
                if (peek() == '}') {
                    pos++;
                    return result;
                }
                while (true) {
                    ws();
                    String key = string();
                    ws();
                    expect(':');
                    result.put(key, value());
                    ws();
                    char c = peek();
                    if (c == '}') {
                        pos++;
                        return result;
                    }
                    if (c != ',') {
                        throw new JsonException("位置 " + pos + " 期望 ',' 或 '}'");
                    }
                    pos++;
                }
            }

            List<Object> array() {
                expect('[');
                List<Object> result = new ArrayList<>();
                ws();
                if (peek() == ']') {
                    pos++;
                    return result;
                }
                while (true) {
                    result.add(value());
                    ws();
                    char c = peek();
                    if (c == ']') {
                        pos++;
                        return result;
                    }
                    if (c != ',') {
                        throw new JsonException("位置 " + pos + " 期望 ',' 或 ']'");
                    }
                    pos++;
                }
            }

            String string() {
                expect('"');
                StringBuilder result = new StringBuilder();
                while (pos < source.length()) {
                    char c = source.charAt(pos++);
                    if (c == '"') {
                        return result.toString();
                    }
                    if (c == '\\') {
                        if (pos >= source.length()) {
                            throw new JsonException("字符串转义意外结束");
                        }
                        char escape = source.charAt(pos++);
                        switch (escape) {
                            case '"', '\\', '/' -> result.append(escape);
                            case 'b' -> result.append('\b');
                            case 'f' -> result.append('\f');
                            case 'n' -> result.append('\n');
                            case 'r' -> result.append('\r');
                            case 't' -> result.append('\t');
                            case 'u' -> {
                                if (pos + 4 > source.length()) {
                                    throw new JsonException("\\u 转义不完整");
                                }
                                String hex = source.substring(pos, pos + 4);
                                try {
                                    result.append((char) Integer.parseInt(hex, 16));
                                } catch (NumberFormatException e) {
                                    throw new JsonException("非法 \\u 转义：" + hex);
                                }
                                pos += 4;
                            }
                            default -> throw new JsonException("非法转义 \\" + escape);
                        }
                    } else {
                        result.append(c);
                    }
                }
                throw new JsonException("字符串未闭合");
            }

            Object number() {
                int start = pos;
                if (peek() == '-') {
                    pos++;
                }
                while (pos < source.length()
                        && "0123456789.eE+-".indexOf(source.charAt(pos)) >= 0) {
                    pos++;
                }
                String number = source.substring(start, pos);
                try {
                    if (number.indexOf('.') >= 0 || number.indexOf('e') >= 0
                            || number.indexOf('E') >= 0) {
                        return Double.parseDouble(number);
                    }
                    return Long.parseLong(number);
                } catch (NumberFormatException e) {
                    throw new JsonException("非法数字：" + number);
                }
            }
        }
    }

    private static final class Check {
        final int index;
        final String title;
        final List<String> notes = new ArrayList<>();
        boolean pass = true;

        Check(int index, String title) {
            this.index = index;
            this.title = title;
        }

        void fail(String message) {
            pass = false;
            notes.add(message);
        }

        void note(String message) {
            notes.add(message);
        }
    }
}
