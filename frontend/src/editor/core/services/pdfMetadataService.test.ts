import { describe, it, expect } from "vitest";
import { extractPDFMetadata } from "@editor/services/pdfMetadataService";
import { TrappedStatus } from "@editor/types/metadata";
import {
  PDFBool,
  PDFDocument,
  PDFName,
  PDFNumber,
  PDFString,
} from "@cantoo/pdf-lib";

describe("pdfMetadataService", () => {
  it("rejects non-PDF files", async () => {
    const file = new File(["not a pdf content"], "test.txt", {
      type: "text/plain",
    });
    const result = await extractPDFMetadata(file);
    expect(result.success).toBe(false);
  });

  it("extracts standard info metadata and custom fields", async () => {
    const doc = await PDFDocument.create();
    doc.setTitle("Sample Document");
    doc.setAuthor("Test Author");
    doc.setSubject("Test Subject");
    doc.setKeywords(["testing", "pdf"]);
    doc.setProducer("Custom Producer");
    doc.setCreator("Custom Creator");
    const d = new Date("2024-06-15T12:00:00Z");
    doc.setCreationDate(d);
    doc.setModificationDate(d);

    const infoDict = (
      doc as unknown as { getInfoDict(): import("@cantoo/pdf-lib").PDFDict }
    ).getInfoDict();
    infoDict.set(
      PDFName.of("StirlingPDFClassification"),
      PDFString.of(JSON.stringify({ labels: ["Invoice", "Finance"] })),
    );
    infoDict.set(PDFName.of("Trapped"), PDFName.of("True"));

    const bytes = await doc.save();
    const file = new File([bytes as unknown as BlobPart], "sample.pdf", {
      type: "application/pdf",
    });

    const result = await extractPDFMetadata(file);
    expect(result.success).toBe(true);
    if (!result.success) return;

    expect(result.metadata.title).toBe("Sample Document");
    expect(result.metadata.author).toBe("Test Author");
    expect(result.metadata.subject).toBe("Test Subject");
    expect(result.metadata.keywords).toBe("testing pdf");
    expect(result.metadata.producer).toBe("Custom Producer");
    expect(result.metadata.creator).toBe("Custom Creator");
    expect(result.metadata.trapped).toBe(TrappedStatus.TRUE);

    const classification = result.metadata.customMetadata.find(
      (entry) => entry.key === "StirlingPDFClassification",
    );
    expect(classification?.value).toBe(
      JSON.stringify({ labels: ["Invoice", "Finance"] }),
    );
  });

  it("keeps numeric and boolean custom entries as text", async () => {
    const doc = await PDFDocument.create();
    const infoDict = (
      doc as unknown as { getInfoDict(): import("@cantoo/pdf-lib").PDFDict }
    ).getInfoDict();
    infoDict.set(PDFName.of("OrderNumber"), PDFNumber.of(42));
    infoDict.set(PDFName.of("Reviewed"), PDFBool.True);
    const bytes = await doc.save();
    const file = new File([bytes as unknown as BlobPart], "custom.pdf", {
      type: "application/pdf",
    });

    const result = await extractPDFMetadata(file);
    expect(result.success).toBe(true);
    if (!result.success) return;
    const values = Object.fromEntries(
      result.metadata.customMetadata.map((entry) => [entry.key, entry.value]),
    );
    expect(values.OrderNumber).toBe("42");
    expect(values.Reviewed).toBe("true");
  });

  it("reads a PDF whose header is preceded by a BOM", async () => {
    const doc = await PDFDocument.create();
    doc.setTitle("BOM Document");
    const bytes = await doc.save();
    const prefixed = new Uint8Array(bytes.length + 3);
    prefixed.set([0xef, 0xbb, 0xbf]);
    prefixed.set(bytes, 3);
    const file = new File([prefixed], "bom.pdf", {
      type: "application/pdf",
    });

    const result = await extractPDFMetadata(file);
    expect(result.success).toBe(true);
    if (!result.success) return;
    expect(result.metadata.title).toBe("BOM Document");
  });
});
