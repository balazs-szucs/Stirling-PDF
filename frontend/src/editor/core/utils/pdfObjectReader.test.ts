import { webcrypto } from "node:crypto";
import { describe, expect, it } from "vitest";
import {
  PdfFileReader,
  appendIncrementalUpdate,
  aesCbcDecrypt,
  aesCbcEncryptRaw,
  aesCbcDecryptRaw,
  md5,
  padPkcs7,
  rc4,
  serializeDict,
  toHex,
  type PdfValue,
} from "@editor/utils/pdfObjectReader";

const subtle = webcrypto.subtle;

function bytes(...values: number[]): Uint8Array {
  return Uint8Array.from(values);
}

describe("pdfObjectReader crypto", () => {
  it("matches the RFC 1321 MD5 vectors", () => {
    expect(toHex(md5(new Uint8Array(0)))).toBe(
      "d41d8cd98f00b204e9800998ecf8427e",
    );
    expect(toHex(md5(new TextEncoder().encode("abc")))).toBe(
      "900150983cd24fb0d6963f7d28e17f72",
    );
    expect(toHex(md5(new TextEncoder().encode("message digest")))).toBe(
      "f96b697d7cb7938d525a2f31aaf161d0",
    );
  });

  it("matches the RC4 test vector", () => {
    // Key "Key", plaintext "Plaintext" (RC4 known-answer vector).
    expect(
      toHex(
        rc4(
          new TextEncoder().encode("Key"),
          bytes(0x50, 0x6c, 0x61, 0x69, 0x6e, 0x74, 0x65, 0x78, 0x74),
        ),
      ),
    ).toBe("bbf316e8d940af0ad3");
  });

  it("matches WebCrypto AES-CBC for 128-bit keys", async () => {
    await crossCheck(16);
  });

  it("matches WebCrypto AES-CBC for 256-bit keys", async () => {
    await crossCheck(32);
  });

  async function crossCheck(keyLength: number): Promise<void> {
    const key = Uint8Array.from(
      { length: keyLength },
      (_, i) => (i * 7 + 3) & 0xff,
    );
    const iv = Uint8Array.from({ length: 16 }, (_, i) => (i * 13 + 1) & 0xff);
    const plain = Uint8Array.from(
      { length: 48 },
      (_, i) => (i * 29 + 5) & 0xff,
    );

    const cryptoKey = await subtle.importKey(
      "raw",
      key,
      { name: "AES-CBC" },
      false,
      ["encrypt", "decrypt"],
    );
    const reference = new Uint8Array(
      await subtle.encrypt({ name: "AES-CBC", iv }, cryptoKey, plain),
    );

    // WebCrypto pads the input; the raw block layer must agree once the
    // plaintext carries the same PKCS#7 padding.
    const mine = aesCbcEncryptRaw(key, iv, padPkcs7(plain));
    expect(toHex(mine)).toBe(toHex(reference));

    // And the decrypt side must recover exactly the padded plaintext.
    expect(toHex(aesCbcDecryptRaw(key, iv, reference))).toBe(
      toHex(padPkcs7(plain)),
    );

    // The PDF string/stream convention is an IV prefix plus PKCS#7 padding.
    const payload = new Uint8Array(16 + reference.length);
    payload.set(iv);
    payload.set(reference, 16);
    expect(toHex(aesCbcDecrypt(key, payload))).toBe(toHex(plain));
  }
});

function buildPdf(objects: string[], size?: number): Uint8Array {
  const encoder = new TextEncoder();
  const header = "%PDF-1.4\n";
  let body = "";
  const offsets: number[] = [];
  objects.forEach((object, index) => {
    offsets.push(header.length + body.length);
    body += `${index + 1} 0 obj\n${object}\nendobj\n`;
  });
  const xrefOffset = header.length + body.length;
  const entries = offsets
    .map((offset) => `${String(offset).padStart(10, "0")} 00000 n \n`)
    .join("");
  const xref = `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n${entries}`;
  const trailer = `trailer\n<< /Size ${size ?? objects.length + 1} /Root 1 0 R >>\nstartxref\n${xrefOffset}\n%%EOF\n`;
  return encoder.encode(header + body + xref + trailer);
}

describe("pdfObjectReader streams and trailers", () => {
  it("strips the EOL before endstream when /Length is indirect", async () => {
    const reader = await PdfFileReader.open(
      buildPdf([
        "<< /Type /Catalog /Pages 2 0 R >>",
        "<< /Type /Pages /Kids [] /Count 0 >>",
        "<< /Length 4 0 R >>\nstream\nHELLO\nendstream",
        "5",
      ]),
    );
    const value = await reader.getObject(3);

    expect(value?.kind).toBe("stream");
    if (value?.kind === "stream") {
      expect(await reader.streamBytes(value)).toEqual(
        new TextEncoder().encode("HELLO"),
      );
    }
  });

  it("keeps an object freed by a newer xref section unreachable", async () => {
    const base = buildPdf([
      "<< /Type /Catalog /Pages 2 0 R >>",
      "<< /Type /Pages /Kids [] /Count 0 >>",
      "<< /Type /OCG /Name (freed) >>",
    ]);
    const text = new TextDecoder("latin1").decode(base);
    const prev = Number(/startxref\s+(\d+)/.exec(text)?.[1]);
    const update = new TextEncoder().encode(
      `xref\n3 1\n0000000000 65535 f \ntrailer\n<< /Size 4 /Root 1 0 R /Prev ${prev} >>\nstartxref\n${base.length}\n%%EOF\n`,
    );
    const combined = new Uint8Array(base.length + update.length);
    combined.set(base);
    combined.set(update, base.length);

    const reader = await PdfFileReader.open(combined);

    expect(await reader.getObject(3)).toBeNull();
  });

  it("keeps /Info and /Encrypt in an appended trailer", () => {
    const output = appendIncrementalUpdate(new Uint8Array(0), [], {
      size: 6,
      root: { num: 1, gen: 0 },
      prev: 0,
      id: null,
      info: { num: 4, gen: 0 },
      encrypt: { kind: "ref", ref: { num: 5, gen: 0 } },
    });
    const text = new TextDecoder().decode(output);

    expect(text).toContain("/Info 4 0 R");
    expect(text).toContain("/Encrypt 5 0 R");
  });

  it("rejects files without a PDF header", async () => {
    await expect(
      PdfFileReader.open(new TextEncoder().encode("<html></html>")),
    ).rejects.toThrow("not a PDF");
  });

  it("recovers a BOM-prefixed file whose xref offsets exclude the BOM", async () => {
    const base = buildPdf([
      "<< /Type /Catalog /Pages 2 0 R >>",
      "<< /Type /Pages /Kids [] /Count 0 >>",
    ]);
    const withBom = new Uint8Array(base.length + 3);
    withBom.set([0xef, 0xbb, 0xbf]);
    withBom.set(base, 3);

    const reader = await PdfFileReader.open(withBom);

    expect(reader.root).toEqual({ num: 1, gen: 0 });
    expect(await reader.getObject(1)).toMatchObject({ kind: "dict" });
  });

  it("recovers when startxref points past the xref table", async () => {
    const base = buildPdf([
      "<< /Type /Catalog /Pages 2 0 R >>",
      "<< /Type /Pages /Kids [] /Count 0 >>",
    ]);
    const text = new TextDecoder("latin1").decode(base);
    const offset = Number(/startxref\s+(\d+)/.exec(text)?.[1]);
    const broken = new TextEncoder().encode(
      text.replace(`startxref\n${offset}`, `startxref\n${offset + 5}`),
    );

    const reader = await PdfFileReader.open(broken);

    expect(reader.root).toEqual({ num: 1, gen: 0 });
    expect(await reader.getObject(2)).toMatchObject({ kind: "dict" });
  });

  it("indexes objects by scanning when the xref and trailer are missing", async () => {
    const base = buildPdf([
      "<< /Type /Catalog /Pages 2 0 R >>",
      "<< /Type /Pages /Kids [] /Count 0 >>",
    ]);
    const text = new TextDecoder("latin1").decode(base);
    const scanOnly = new TextEncoder().encode(
      text.slice(0, text.indexOf("xref\n")) + "%%EOF\n",
    );

    const reader = await PdfFileReader.open(scanOnly);

    expect(reader.root).toEqual({ num: 1, gen: 0 });
    expect(await reader.getObject(1)).toMatchObject({ kind: "dict" });
  });

  it("reserves object numbers up to the trailer /Size", async () => {
    const reader = await PdfFileReader.open(
      buildPdf(
        [
          "<< /Type /Catalog /Pages 2 0 R >>",
          "<< /Type /Pages /Kids [] /Count 0 >>",
        ],
        20,
      ),
    );

    expect(reader.maxObjectNum).toBe(19);
  });

  it("bounds nesting so a malformed value cannot overflow the stack", async () => {
    const nested = "[".repeat(300) + "]".repeat(300);
    const reader = await PdfFileReader.open(
      buildPdf([
        "<< /Type /Catalog /Pages 2 0 R >>",
        "<< /Type /Pages /Kids [] /Count 0 >>",
        nested,
      ]),
    );

    expect(await reader.getObject(3)).toBeNull();
  });

  it("serializes dict edits without touching encrypted string bytes", () => {
    const source = new Map<string, PdfValue>([
      ["Keep", { kind: "name", name: "ON" }],
      ["Gone", { kind: "number", value: 1 }],
      [
        "Cipher",
        {
          kind: "string",
          bytes: bytes(0xab, 0xcd),
          plain: false,
          objNum: 1,
          gen: 0,
        },
      ],
      [
        "Plain",
        {
          kind: "string",
          bytes: new TextEncoder().encode("hi"),
          plain: true,
          objNum: 1,
          gen: 0,
        },
      ],
    ]);
    const edits = new Map<string, string | null>([
      ["Gone", null],
      ["Add", "/OFF"],
    ]);

    expect(serializeDict(source, edits, false)).toBe(
      "<< /Keep /ON /Cipher <abcd> /Plain <6869> /Add /OFF >>",
    );
    expect(serializeDict(source, new Map(), true)).toBe(
      "<< /Keep /ON /Gone 1 /Cipher <abcd> >>",
    );
    expect(serializeDict(source, new Map(), true, true)).toBe(
      "<< /Keep /ON /Gone 1 >>",
    );
  });
});
