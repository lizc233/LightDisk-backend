package com.star.service;

import com.star.model.entity.StorageFile;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

@Service
public class FileTextExtractService {

    public static final long MAX_FILE_SIZE = 20L * 1024 * 1024;
    public static final int MAX_TEXT_LENGTH = 500_000;
    private static final Set<String> SUPPORTED = new HashSet<>(Arrays.asList("txt", "doc", "docx"));

    public boolean supports(StorageFile storageFile) {
        return storageFile != null && SUPPORTED.contains(extension(storageFile));
    }

    public String extract(StorageFile storageFile) throws Exception {
        if (storageFile == null || !supports(storageFile)) {
            throw new UnsupportedOperationException("仅支持 TXT、DOC、DOCX 正文索引");
        }
        Path path = Paths.get(storageFile.getRealPath());
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("物理文件不存在");
        }
        long size = Files.size(path);
        if (size > MAX_FILE_SIZE) {
            throw new UnsupportedOperationException("文件超过 20MB，跳过正文索引");
        }

        String ext = extension(storageFile);
        String text;
        if ("txt".equals(ext)) {
            text = extractTxt(path);
        } else if ("doc".equals(ext)) {
            text = extractDoc(path.toFile());
        } else {
            text = extractDocx(path.toFile());
        }
        text = normalize(text);
        return text.length() <= MAX_TEXT_LENGTH ? text : text.substring(0, MAX_TEXT_LENGTH);
    }

    private String extractTxt(Path path) throws Exception {
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB
                && bytes[2] == (byte) 0xBF) {
            bytes = Arrays.copyOfRange(bytes, 3, bytes.length);
        }
        try {
            return strictDecode(bytes, StandardCharsets.UTF_8);
        } catch (CharacterCodingException ignored) {
            return strictDecode(bytes, Charset.forName("GB18030"));
        }
    }

    private String strictDecode(byte[] bytes, Charset charset) throws CharacterCodingException {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer decoded = decoder.decode(ByteBuffer.wrap(bytes));
        return decoded.toString();
    }

    private String extractDoc(File file) throws Exception {
        try (InputStream input = new FileInputStream(file);
             WordExtractor extractor = new WordExtractor(input)) {
            return extractor.getText();
        }
    }

    private String extractDocx(File file) throws Exception {
        try (InputStream input = new FileInputStream(file);
             XWPFDocument document = new XWPFDocument(input);
             XWPFWordExtractor extractor = new XWPFWordExtractor(document)) {
            return extractor.getText();
        }
    }

    private String extension(StorageFile storageFile) {
        String ext = storageFile.getFileExtension();
        if (ext == null || ext.trim().isEmpty()) {
            ext = storageFile.getFileType();
        }
        return ext == null ? "" : ext.trim().toLowerCase(Locale.ROOT).replaceFirst("^\\.", "");
    }

    private String normalize(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\u0000", "")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replaceAll("[\\t\\x0B\\f]+", " ")
                .replaceAll("[ ]{2,}", " ")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }
}
