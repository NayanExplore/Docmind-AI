package com.substring.docmind.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.substring.docmind.exception.DocumentProcessingException;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class DocumentParserService {

    private static final Logger log = LoggerFactory.getLogger(DocumentParserService.class);
    private static final int MIN_TEXT_THRESHOLD = 20;
    private static final long MAX_OCR_PDF_BYTES = 19L * 1024 * 1024;
    private static final int MAX_RENDERED_OCR_PAGES = 15;
    private static final Pattern PAGE_MARKER_PATTERN = Pattern.compile("---\\s*PAGE\\s+(\\d+)\\s*---", Pattern.CASE_INSENSITIVE);
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

    private final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;
    private final String geminiApiKey;
    private final String geminiChatModel;

    public DocumentParserService(
            ObjectMapper objectMapper,
            @Value("${spring.ai.openai.api-key:}") String geminiApiKey,
            @Value("${spring.ai.openai.chat.model:gemini-2.5-flash}") String geminiChatModel) {
        this.objectMapper = objectMapper;
        this.geminiApiKey = geminiApiKey;
        this.geminiChatModel = geminiChatModel;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .build();
    }

    public List<Document> parse(MultipartFile file) {

        String fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "document";
        String contentType = file.getContentType() != null ? file.getContentType().toLowerCase() : "";

        log.info("Parsing document: {}, size: {} bytes, contentType: {}", fileName, file.getSize(), contentType);

        try {
            byte[] fileBytes = file.getBytes();
            Resource resource = new ByteArrayResource(fileBytes) {
                @Override
                public @Nullable String getFilename() {
                    return fileName;
                }
            };

            if (fileName.toLowerCase().matches(".*\\.(jpg|jpeg|png|gif|bmp|webp)$") || contentType.startsWith("image/")) {
                throw new DocumentProcessingException("Image files (" + fileName + ") cannot be indexed because they do not contain extractable text. Please upload text documents such as PDF, DOCX, TXT, MD, or CSV.");
            }

            if (fileName.toLowerCase().endsWith(".pdf") || contentType.contains("pdf")) {
                return parsePdf(resource, fileBytes, fileName);
            } else {
                return parseGenericFile(resource);
            }

        } catch (DocumentProcessingException e) {
            throw e;
        } catch (IOException e) {
            log.error("Failed to read file bytes {}", fileName, e);
            throw new DocumentProcessingException("Could not read uploaded file : " + fileName, e);
        } catch (Exception e) {
            log.error("Error during document parsing: {}", fileName, e);
            throw new DocumentProcessingException("Failed to parse document content: " + fileName, e);
        }
    }

    private List<Document> parsePdf(Resource resource, byte[] pdfBytes, String fileName) {
        List<Document> docs = List.of();
        try {
            PdfDocumentReaderConfig config = PdfDocumentReaderConfig.builder()
                    .withPageBottomMargin(0)
                    .withPageTopMargin(0)
                    .build();

            PagePdfDocumentReader documentReader = new PagePdfDocumentReader(resource, config);
            docs = documentReader.read();
        } catch (Exception e) {
            log.warn("PagePdfDocumentReader failed for {}, attempting OCR fallback: {}", fileName, e.getMessage());
        }

        if (hasExtractableText(docs)) {
            return docs;
        }

        log.info("PDF '{}' yielded no selectable text. Attempting Gemini Vision OCR fallback...", fileName);
        return extractPdfTextWithGemini(pdfBytes, fileName);
    }

    private boolean hasExtractableText(List<Document> docs) {
        if (docs == null || docs.isEmpty()) {
            return false;
        }
        int totalChars = 0;
        for (Document doc : docs) {
            String text = doc.getText();
            if (text != null) {
                totalChars += text.trim().length();
                if (totalChars >= MIN_TEXT_THRESHOLD) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Extracts text from scanned or vector-outlined PDFs using Gemini Vision OCR,
     * falling back to PDFBox page-image rendering if direct PDF extraction yields empty output.
     */
    private List<Document> extractPdfTextWithGemini(byte[] pdfBytes, String fileName) {
        if (pdfBytes.length > MAX_OCR_PDF_BYTES) {
            throw new DocumentProcessingException("Scanned PDF '" + fileName + "' exceeds the 19 MB OCR limit. Please upload a smaller or text-based PDF.");
        }
        if (geminiApiKey == null || geminiApiKey.isBlank() || "your_gemini_api_key_here".equals(geminiApiKey)) {
            throw new DocumentProcessingException("Document appears to be scanned without selectable text, and OCR API key is not configured.");
        }

        try {
            String directPrompt =
                    "Convert all content visible in this PDF document into clean, well-structured Markdown notes for search indexing. " +
                    "Capture every heading, course code, marking scheme, table, unit, topic, textbook, and reference shown. " +
                    "Separate pages with a line formatted as '--- PAGE X ---' (starting with '--- PAGE 1 ---'). " +
                    "Output only the structured Markdown content.";

            String extractedText = callGeminiWithInlineData(
                    "application/pdf",
                    pdfBytes,
                    directPrompt,
                    fileName
            );

            if (!extractedText.isBlank()) {
                List<Document> ocrDocs = splitOcrPages(extractedText, fileName);
                log.info("Gemini direct PDF OCR extracted {} page(s) ({} chars) from '{}'",
                        ocrDocs.size(), extractedText.length(), fileName);
                return ocrDocs;
            }

            log.warn("Direct Gemini PDF OCR returned blank text for '{}'. Falling back to PDFBox PNG page rendering...", fileName);
            List<Document> renderedDocs = extractPdfViaRenderedImages(pdfBytes, fileName);
            if (!renderedDocs.isEmpty()) {
                return renderedDocs;
            }

            throw new DocumentProcessingException("Document appears to be empty or unscannable even after OCR: " + fileName);
        } catch (DocumentProcessingException e) {
            throw e;
        } catch (Exception e) {
            log.error("Gemini OCR failed for {}: {}", fileName, e.getMessage(), e);
            throw new DocumentProcessingException("Failed to extract text from scanned PDF '" + fileName + "': " + e.getMessage(), e);
        }
    }

    private List<Document> extractPdfViaRenderedImages(byte[] pdfBytes, String fileName) throws IOException {
        System.setProperty("java.awt.headless", "true");
        List<Document> docs = new ArrayList<>();
        try (PDDocument pdDocument = Loader.loadPDF(pdfBytes)) {
            int totalPages = pdDocument.getNumberOfPages();
            int pagesToProcess = Math.min(totalPages, MAX_RENDERED_OCR_PAGES);
            if (totalPages > MAX_RENDERED_OCR_PAGES) {
                log.warn("PDF '{}' has {} pages; rendering first {} pages for image OCR.", fileName, totalPages, pagesToProcess);
            }

            PDFRenderer renderer = new PDFRenderer(pdDocument);
            String pagePrompt =
                    "Read this document page image carefully and convert all visible text, headings, tables, " +
                    "bullet points, and details into clean Markdown for search indexing. Output only the extracted content.";

            for (int i = 0; i < pagesToProcess; i++) {
                BufferedImage pageImage = renderer.renderImageWithDPI(i, 150, ImageType.RGB);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(pageImage, "png", baos);
                byte[] pngBytes = baos.toByteArray();

                String pageText = callGeminiWithInlineData("image/png", pngBytes, pagePrompt, fileName + " [page " + (i + 1) + "]");
                if (!pageText.isBlank()) {
                    docs.add(buildOcrDocument(pageText, i + 1, fileName));
                }
            }
        }
        log.info("PDFBox PNG + Gemini Vision OCR extracted {} non-empty page(s) from '{}'", docs.size(), fileName);
        return docs;
    }

    private String callGeminiWithInlineData(String mimeType, byte[] dataBytes, String promptText, String contextLabel) throws IOException {
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode contents = root.putArray("contents");
        ObjectNode content = contents.addObject();
        ArrayNode parts = content.putArray("parts");

        ObjectNode inlineDataPart = parts.addObject();
        ObjectNode inlineData = inlineDataPart.putObject("inline_data");
        inlineData.put("mime_type", mimeType);
        inlineData.put("data", Base64.getEncoder().encodeToString(dataBytes));

        ObjectNode textPart = parts.addObject();
        textPart.put("text", promptText);

        ObjectNode generationConfig = root.putObject("generationConfig");
        generationConfig.put("temperature", 0.1);
        generationConfig.put("maxOutputTokens", 8192);

        String requestJson = objectMapper.writeValueAsString(root);
        Response response = callGeminiGenerateContent(geminiChatModel, requestJson);
        if (response.code() == 404 && !"gemini-2.5-flash".equals(geminiChatModel)) {
            log.warn("Gemini model '{}' returned 404 for OCR, retrying with gemini-2.5-flash", geminiChatModel);
            response.close();
            response = callGeminiGenerateContent("gemini-2.5-flash", requestJson);
        }

        try (Response finalResponse = response) {
            String responseBody = finalResponse.body() != null ? finalResponse.body().string() : "";
            if (!finalResponse.isSuccessful()) {
                log.error("Gemini OCR request failed for '{}' with status {}: {}", contextLabel, finalResponse.code(), responseBody);
                throw new DocumentProcessingException("OCR extraction failed for '" + contextLabel + "' (HTTP " + finalResponse.code() + ").");
            }

            String extractedText = parseGeminiResponseText(responseBody);
            if (extractedText.isBlank()) {
                String snippet = responseBody.length() > 800 ? responseBody.substring(0, 800) + "..." : responseBody;
                log.warn("Gemini returned empty text for '{}'. Raw response: {}", contextLabel, snippet);
            }
            return extractedText;
        }
    }

    private Response callGeminiGenerateContent(String model, String requestJson) throws IOException {
        String endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
        RequestBody body = RequestBody.create(requestJson, JSON_MEDIA_TYPE);
        Request request = new Request.Builder()
                .url(endpoint)
                .header("x-goog-api-key", geminiApiKey)
                .post(body)
                .build();
        return httpClient.newCall(request).execute();
    }

    private String parseGeminiResponseText(String responseBody) throws IOException {
        JsonNode root = objectMapper.readTree(responseBody);
        JsonNode candidates = root.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            return "";
        }
        JsonNode parts = candidates.get(0).path("content").path("parts");
        if (!parts.isArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : parts) {
            if (!part.path("thought").asBoolean(false) && part.hasNonNull("text")) {
                sb.append(part.get("text").asText());
            }
        }
        return sb.toString().trim();
    }

    private List<Document> splitOcrPages(String extractedText, String fileName) {
        Matcher matcher = PAGE_MARKER_PATTERN.matcher(extractedText);
        List<Document> pages = new ArrayList<>();

        int lastEnd = 0;
        int currentPageNum = 1;
        boolean foundMarker = false;

        while (matcher.find()) {
            if (foundMarker) {
                String pageContent = extractedText.substring(lastEnd, matcher.start()).trim();
                if (!pageContent.isEmpty()) {
                    pages.add(buildOcrDocument(pageContent, currentPageNum, fileName));
                }
            }
            foundMarker = true;
            currentPageNum = Integer.parseInt(matcher.group(1));
            lastEnd = matcher.end();
        }

        if (foundMarker) {
            String tailContent = extractedText.substring(lastEnd).trim();
            if (!tailContent.isEmpty()) {
                pages.add(buildOcrDocument(tailContent, currentPageNum, fileName));
            }
        }

        if (pages.isEmpty()) {
            pages.add(buildOcrDocument(extractedText.trim(), 1, fileName));
        }
        return pages;
    }

    private Document buildOcrDocument(String text, int pageNumber, String fileName) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("page_number", pageNumber);
        metadata.put("file_name", fileName);
        metadata.put("extraction_method", "gemini_ocr");
        return new Document(text, metadata);
    }

    private List<Document> parseGenericFile(Resource resource) {
        TikaDocumentReader tikaDocumentReader = new TikaDocumentReader(resource);
        return tikaDocumentReader.read();
    }
}
