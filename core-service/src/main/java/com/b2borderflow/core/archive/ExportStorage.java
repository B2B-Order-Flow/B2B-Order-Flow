package com.b2borderflow.core.archive;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Файлы выгрузок во временном каталоге ядра (docs/system/archive-export.md, 6.4). */
@Component
public class ExportStorage {

    private final Path root;

    public ExportStorage(@Value("${app.exports.directory:${java.io.tmpdir}/b2b-orderflow-exports}") String directory) {
        this.root = Path.of(directory).toAbsolutePath().normalize();
    }

    public Path newFile(UUID exportId, ExportFormat format) {
        try {
            Files.createDirectories(root);
            return root.resolve(fileName(exportId, format));
        } catch (IOException ex) {
            throw new UncheckedIOException("Не удалось создать каталог выгрузок", ex);
        }
    }

    public Path existingFile(ExportJob job) {
        if (job.getFilePath() == null) {
            return null;
        }
        Path path = Path.of(job.getFilePath()).toAbsolutePath().normalize();
        if (!path.startsWith(root)) {
            throw new IllegalStateException("Путь выгрузки вне каталога экспорта");
        }
        return Files.exists(path) ? path : null;
    }

    public void delete(ExportJob job) {
        Path path = existingFile(job);
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ex) {
                throw new UncheckedIOException("Не удалось удалить файл выгрузки", ex);
            }
        }
    }

    /** Удаляет файл, который мог остаться от прерванного задания до записи filePath. */
    public void deleteExpected(ExportJob job) {
        Path path = root.resolve(fileName(job.getId(), job.getFormat()));
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            throw new UncheckedIOException("Не удалось удалить файл прерванной выгрузки", ex);
        }
    }

    private static String fileName(UUID exportId, ExportFormat format) {
        return "export-" + exportId + "." + format.name().toLowerCase(Locale.ROOT);
    }
}
