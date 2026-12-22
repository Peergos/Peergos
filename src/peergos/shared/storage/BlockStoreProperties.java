package peergos.shared.storage;

import peergos.shared.cbor.*;

import java.util.*;

public class BlockStoreProperties implements Cborable {
    public final boolean directWrites, publicReads, authedReads;
    public final Optional<String> basePublicReadUrl;
    public final Optional<String> baseAuthedUrl;
    /** A presigned url for a page in the bucket that a browser can write blocks through without CORS preflights */
    public final Optional<String> s3Uploader;
    /** Whether a whole chunk's blocks can be read in one request, as from the local app's server */
    public final boolean chunkReads;

    public BlockStoreProperties(boolean directWrites,
                                boolean publicReads,
                                boolean authedReads,
                                Optional<String> basePublicReadUrl,
                                Optional<String> baseAuthedUrl,
                                Optional<String> s3Uploader,
                                boolean chunkReads) {
        this.directWrites = directWrites;
        this.publicReads = publicReads;
        this.authedReads = authedReads;
        this.basePublicReadUrl = basePublicReadUrl;
        this.baseAuthedUrl = baseAuthedUrl;
        this.s3Uploader = s3Uploader;
        this.chunkReads = chunkReads;
    }

    public BlockStoreProperties(boolean directWrites,
                                boolean publicReads,
                                boolean authedReads,
                                Optional<String> basePublicReadUrl,
                                Optional<String> baseAuthedUrl,
                                Optional<String> s3Uploader) {
        this(directWrites, publicReads, authedReads, basePublicReadUrl, baseAuthedUrl, s3Uploader, false);
    }

    public BlockStoreProperties(boolean directWrites,
                                boolean publicReads,
                                boolean authedReads,
                                Optional<String> basePublicReadUrl,
                                Optional<String> baseAuthedUrl) {
        this(directWrites, publicReads, authedReads, basePublicReadUrl, baseAuthedUrl, Optional.empty());
    }

    public BlockStoreProperties withS3Uploader(String url) {
        return new BlockStoreProperties(directWrites, publicReads, authedReads, basePublicReadUrl, baseAuthedUrl, Optional.of(url), chunkReads);
    }

    public BlockStoreProperties withChunkReads() {
        return new BlockStoreProperties(directWrites, publicReads, authedReads, basePublicReadUrl, baseAuthedUrl, s3Uploader, true);
    }

    public boolean useDirectBlockStore() {
        return directWrites || publicReads;
    }

    public static BlockStoreProperties empty() {
        return new BlockStoreProperties(false, false, false, Optional.empty(), Optional.empty());
    }

    @Override
    public CborObject toCbor() {
        Map<String, Cborable> props = new TreeMap<>();
        props.put("w", new CborObject.CborBoolean(directWrites));
        props.put("pr", new CborObject.CborBoolean(publicReads));
        props.put("ar", new CborObject.CborBoolean(authedReads));
        basePublicReadUrl.ifPresent(base -> props.put("b", new CborObject.CborString(base)));
        baseAuthedUrl.ifPresent(base -> props.put("ba", new CborObject.CborString(base)));
        s3Uploader.ifPresent(url -> props.put("u", new CborObject.CborString(url)));
        if (chunkReads)
            props.put("cr", new CborObject.CborBoolean(true));
        return CborObject.CborMap.build(props);
    }

    public static BlockStoreProperties fromCbor(Cborable cbor) {
        CborObject.CborMap map = (CborObject.CborMap) cbor;
        Optional<String> basePublic = map.getOptional("b", c -> ((CborObject.CborString)c).value);
        Optional<String> baseAuthed = map.getOptional("ba", c -> ((CborObject.CborString)c).value);
        Optional<String> s3Uploader = map.getOptional("u", c -> ((CborObject.CborString)c).value);
        boolean directWrites = map.getBoolean("w");
        boolean publicReads = map.getBoolean("pr");
        boolean authedReads = map.getBoolean("ar");
        return new BlockStoreProperties(directWrites, publicReads, authedReads, basePublic, baseAuthed, s3Uploader, map.getBoolean("cr", false));
    }
}
