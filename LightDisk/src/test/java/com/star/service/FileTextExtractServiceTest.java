package com.star.service;

import com.star.model.entity.StorageFile;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileTextExtractServiceTest {

    private final FileTextExtractService service = new FileTextExtractService();

    @TempDir
    Path tempDir;

    @Test
    void extractsUtf8TxtAndNormalizesWhitespace() throws Exception {
        Path file = tempDir.resolve("note.txt");
        Files.write(file, "正文搜索\r\n\r\n\r\n第二段".getBytes("UTF-8"));

        assertEquals("正文搜索\n\n第二段", service.extract(storage(file, "txt")));
    }

    @Test
    void fallsBackToGb18030ForLegacyTxt() throws Exception {
        Path file = tempDir.resolve("legacy.txt");
        Files.write(file, "旧编码资料检索".getBytes(Charset.forName("GB18030")));

        assertEquals("旧编码资料检索", service.extract(storage(file, "txt")));
    }

    @Test
    void extractsDocxParagraphText() throws Exception {
        Path file = tempDir.resolve("course.docx");
        try (XWPFDocument document = new XWPFDocument();
             OutputStream output = Files.newOutputStream(file)) {
            document.createParagraph().createRun().setText("课程设计正文关键字");
            document.write(output);
        }

        assertTrue(service.extract(storage(file, "docx")).contains("课程设计正文关键字"));
    }

    private StorageFile storage(Path path, String extension) throws Exception {
        StorageFile storage = new StorageFile();
        storage.setRealPath(path.toString());
        storage.setFileExtension(extension);
        storage.setFileSize(Files.size(path));
        return storage;
    }
}
