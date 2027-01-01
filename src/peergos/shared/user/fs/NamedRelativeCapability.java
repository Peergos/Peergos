package peergos.shared.user.fs;

import jsinterop.annotations.JsMethod;
import peergos.shared.cbor.*;
import peergos.shared.inode.*;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

public class NamedRelativeCapability implements Cborable {
    public final PathElement name;
    public final RelativeCapability cap;
    public final Optional<Boolean> isDir;
    public final Optional<String> mimetype;
    public final Optional<LocalDateTime> created;
    // fields a later version added, kept when this one rewrites the directory chunk this is in
    private final Map<String, Cborable> unknown;

    private NamedRelativeCapability(PathElement name,
                                    RelativeCapability cap,
                                    Optional<Boolean> isDir,
                                    Optional<String> mimetype,
                                    Optional<LocalDateTime> created,
                                    Map<String, Cborable> unknown) {
        this.name = name;
        this.cap = cap;
        this.isDir = isDir;
        this.mimetype = mimetype;
        this.created = created;
        this.unknown = unknown;
    }

    public NamedRelativeCapability(PathElement name,
                                   RelativeCapability cap,
                                   Optional<Boolean> isDir,
                                   Optional<String> mimetype,
                                   Optional<LocalDateTime> created) {
        this(name, cap, isDir, mimetype, created, Collections.emptyMap());
    }

    public NamedRelativeCapability(String name,
                                   RelativeCapability cap,
                                   Optional<Boolean> isDir,
                                   Optional<String> mimetype,
                                   Optional<LocalDateTime> created) {
        this(new PathElement(name), cap, isDir, mimetype, created);
    }

    public NamedRelativeCapability withCap(RelativeCapability newCap) {
        return new NamedRelativeCapability(name, newCap, isDir, mimetype, created, unknown);
    }

    public NamedAbsoluteCapability toAbsolute(AbsoluteCapability source) {
        return new NamedAbsoluteCapability(name, cap.toAbsolute(source), isDir, mimetype, created);
    }

    @JsMethod
    public String name() {
        return name.name;
    }

    @JsMethod
    public boolean isDir() {
        return isDir.orElse(false);
    }

    @JsMethod
    public LocalDateTime created() {
        return created.orElse(LocalDateTime.MIN);
    }

    @JsMethod
    public String mimeType() {
        return mimetype.orElse("application/octet-stream");
    }

    private void addCbor(String key, CborObject val, CborObject.CborMap m) {
        if (m.containsKey(key))
            throw new IllegalStateException("Incompatible cbor");
        m.put(key, val);
    }

    @Override
    public CborObject toCbor() {
        CborObject.CborMap cbor = cap.toCbor(); // This is to ensure binary compatibility for old code with new data
        // w, m, a, k, l, f, g, h are taken
        addCbor("n", new CborObject.CborString(name.name), cbor);
        isDir.ifPresent(d -> addCbor("d", new CborObject.CborBoolean(d), cbor));
        mimetype.ifPresent(m -> addCbor("t", new CborObject.CborString(m), cbor));
        created.ifPresent(c -> addCbor("c", new CborObject.CborLong(c.toEpochSecond(ZoneOffset.UTC)), cbor));
        unknown.forEach((k, v) -> addCbor(k, v.toCbor(), cbor));
        return cbor;
    }

    private static final Set<String> KNOWN = Set.of("w", "m", "a", "k", "l", "f", "g", "h", "n", "d", "t", "c");

    public static NamedRelativeCapability fromCbor(Cborable cbor) {
        if (! (cbor instanceof CborObject.CborMap))
            throw new IllegalStateException("Invalid cbor");
        CborObject.CborMap map = ((CborObject.CborMap) cbor);

        String name = map.getString("n");
        RelativeCapability cap = RelativeCapability.fromCbor(cbor);
        Optional<Boolean> isDir = map.getOptional("d", c -> ((CborObject.CborBoolean)c).value);
        Optional<String> mimetype = map.getOptional("t", c -> ((CborObject.CborString)c).value);
        Optional<LocalDateTime> created = map.getOptional("c", c -> LocalDateTime.ofEpochSecond(((CborObject.CborLong)c).value, 0, ZoneOffset.UTC));
        Map<String, Cborable> unknown = new HashMap<>();
        for (String key : map.keySet())
            if (! KNOWN.contains(key))
                unknown.put(key, map.get(key));
        return new NamedRelativeCapability(new PathElement(name), cap, isDir, mimetype, created,
                unknown.isEmpty() ? Collections.emptyMap() : unknown);
    }
}
