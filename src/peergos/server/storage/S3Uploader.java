package peergos.server.storage;

import java.nio.charset.StandardCharsets;

/** A page served from the bucket itself, which a browser frames to write blocks.
 *
 *  A PUT from the web ui to S3 is cross origin and carries signed headers, so the browser sends a CORS preflight
 *  before every one, and each presigned url is different, so none of them are cached. From this page the PUTs are
 *  same origin, which never need one.
 *
 *  The key can't be a block's, which are upper case base32, so no write a user is authorised for can replace it.
 */
public class S3Uploader {

    public static final String KEY = "peergos-s3-uploader.html";

    public static final byte[] PAGE = ("<!DOCTYPE html>\n" +
            "<html><head><meta charset=\"utf-8\"><title>Peergos uploader</title></head><body><script>\n" +
            "\"use strict\";\n" +
            "const parentOrigin = decodeURIComponent(location.hash.substring(1));\n" +
            "function reply(msg, transfer) {\n" +
            "    window.parent.postMessage(msg, parentOrigin, transfer || []);\n" +
            "}\n" +
            "window.addEventListener(\"message\", e => {\n" +
            "    if (e.source !== window.parent || e.origin !== parentOrigin)\n" +
            "        return;\n" +
            "    const m = e.data;\n" +
            "    if (m.type !== \"put\")\n" +
            "        return;\n" +
            "    if (new URL(m.url).origin !== location.origin) {\n" +
            "        reply({id: m.id, status: 0, error: \"not this origin\"});\n" +
            "        return;\n" +
            "    }\n" +
            "    const req = new XMLHttpRequest();\n" +
            "    req.open(\"PUT\", m.url);\n" +
            "    req.responseType = \"arraybuffer\";\n" +
            "    for (let i = 0; i + 1 < m.headers.length; i += 2) {\n" +
            "        const name = m.headers[i];\n" +
            "        if (name !== \"Host\" && name !== \"Content-Length\")\n" +
            "            req.setRequestHeader(name, m.headers[i + 1]);\n" +
            "    }\n" +
            "    req.timeout = m.timeout;\n" +
            "    req.onload = () => reply({id: m.id, status: req.status, response: req.response}, req.response ? [req.response] : []);\n" +
            "    req.onerror = () => reply({id: m.id, status: 0, error: \"network\"});\n" +
            "    req.onabort = () => reply({id: m.id, status: 0, error: \"abort\"});\n" +
            "    req.ontimeout = () => reply({id: m.id, status: 0, error: \"timeout\"});\n" +
            "    req.send(m.data);\n" +
            "});\n" +
            "if (parentOrigin.startsWith(\"http\"))\n" +
            "    reply({type: \"ready\"});\n" +
            "</script></body></html>\n").getBytes(StandardCharsets.UTF_8);
}
