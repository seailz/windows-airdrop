package com.seailz.windowsairdrop;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.awt.AWTException;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@SpringBootApplication
public class Main {
    public static void main(String[] args) {
        new SpringApplicationBuilder(Main.class)
            .headless(false)
            .run(args);
    }
}

@RestController
class UploadController {
    private final String expectedToken;
    private final Path uploadRoot;
    private final NotificationService notificationService;

    UploadController(
        @Value("${airdrop.token:change-me-please}") String expectedToken,
        @Value("${airdrop.upload-dir:uploads}") String uploadRoot,
        NotificationService notificationService
    ) throws IOException {
        this.expectedToken = expectedToken;
        this.uploadRoot = Path.of(uploadRoot).toAbsolutePath().normalize();
        this.notificationService = notificationService;
        Files.createDirectories(this.uploadRoot);
    }

    @PostMapping(path = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Map<String, Object>> upload(
        @RequestParam(value = "token", required = false) String token,
        @RequestParam(value = "text", required = false) String text,
        @RequestParam(value = "file", required = false) List<MultipartFile> files
    ) {
        try {
            if (!tokenMatches(token)) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("ok", false, "error", "Invalid token"));
            }

            List<MultipartFile> uploadFiles = files == null
                ? List.of()
                : files.stream().filter(file -> !file.isEmpty()).toList();
            boolean hasText = text != null && !text.isEmpty();
            if (!hasText && uploadFiles.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "Expected text or file"));
            }

            ReceivedUpload receivedUpload = saveUpload(text, uploadFiles);
            notificationService.show(receivedUpload.toClipboardPayload());

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("files", receivedUpload.files().size());
            response.put("text", hasText);
            response.put("storedAt", receivedUpload.directory().toString());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.internalServerError().body(Map.of("ok", false, "error", "Upload failed"));
        }
    }

    private ReceivedUpload saveUpload(String text, List<MultipartFile> files) throws IOException {
        Path directory = uploadRoot.resolve(timestampName()).normalize();
        if (!directory.startsWith(uploadRoot)) {
            throw new IOException("Refusing to write outside upload directory: " + directory);
        }

        Files.createDirectories(directory);
        List<Path> savedFiles = files.stream()
            .map(file -> saveFile(directory, file))
            .toList();

        if (text != null && !text.isEmpty()) {
            Files.writeString(uniqueFile(directory, "text.txt"), text, StandardCharsets.UTF_8);
        }

        return new ReceivedUpload(text, savedFiles, directory);
    }

    private Path saveFile(Path directory, MultipartFile file) {
        try {
            String filename = sanitizeFilename(file.getOriginalFilename());
            Path destination = uniqueFile(directory, filename);
            file.transferTo(destination);
            return destination;
        } catch (IOException e) {
            e.printStackTrace();
            throw new UploadSaveException(e);
        }
    }

    private boolean tokenMatches(String token) {
        return MessageDigest.isEqual(
            Objects.requireNonNullElse(token, "").getBytes(StandardCharsets.UTF_8),
            expectedToken.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static Path uniqueFile(Path directory, String filename) throws IOException {
        Path candidate = directory.resolve(filename).normalize();
        if (!candidate.startsWith(directory)) {
            throw new IOException("Refusing to write outside upload directory: " + filename);
        }

        if (!Files.exists(candidate)) {
            return candidate;
        }

        String base = filename;
        String extension = "";
        int dot = filename.lastIndexOf('.');
        if (dot > 0) {
            base = filename.substring(0, dot);
            extension = filename.substring(dot);
        }

        for (int i = 1; i < 10_000; i++) {
            candidate = directory.resolve(base + "-" + i + extension).normalize();
            if (!candidate.startsWith(directory)) {
                throw new IOException("Refusing to write outside upload directory: " + filename);
            }
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }

        throw new IOException("Could not find an unused filename for " + filename);
    }

    private static String sanitizeFilename(String submittedFilename) {
        String filename = Objects.requireNonNullElse(submittedFilename, "upload.bin").replace('\\', '/');
        int slash = filename.lastIndexOf('/');
        if (slash >= 0) {
            filename = filename.substring(slash + 1);
        }

        filename = filename
            .replaceAll("[\\x00-\\x1f<>:\"/\\\\|?*]", "_")
            .replaceAll("\\s+", " ")
            .trim();

        while (filename.startsWith(".")) {
            filename = filename.substring(1);
        }

        if (filename.isBlank()) {
            filename = "upload.bin";
        }

        return filename.length() > 180 ? filename.substring(0, 180).trim() : filename;
    }

    private static String timestampName() {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        return timestamp + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}

@Service
class NotificationService {
    private final TrayIcon trayIcon;
    private volatile ClipboardPayload latestPayload;

    NotificationService() {
        TrayIcon icon = null;
        boolean enabled = !"false".equalsIgnoreCase(System.getenv().getOrDefault("AIRDROP_NOTIFICATIONS", "true"));
        if (!enabled) {
            System.out.println("Windows notifications are disabled by AIRDROP_NOTIFICATIONS=false.");
            trayIcon = null;
            return;
        }

        try {
            if (GraphicsEnvironment.isHeadless()) {
                System.err.println("Windows notifications are disabled because Java is running headless.");
            } else if (!SystemTray.isSupported()) {
                System.err.println("Windows system tray notifications are not supported in this session.");
            } else {
                icon = new TrayIcon(createTrayImage(), "Windows Airdrop");
                icon.setImageAutoSize(true);
                icon.addActionListener(event -> copyLatestPayload());
                SystemTray.getSystemTray().add(icon);
            }
        } catch (AWTException | RuntimeException e) {
            e.printStackTrace();
        }

        trayIcon = icon;
    }

    void show(ClipboardPayload payload) {
        latestPayload = payload;
        if (trayIcon == null) {
            System.out.println("Received upload: " + payload.notificationMessage());
            return;
        }

        trayIcon.displayMessage(payload.notificationTitle(), payload.notificationMessage(), TrayIcon.MessageType.INFO);
    }

    private void copyLatestPayload() {
        ClipboardPayload payload = latestPayload;
        if (payload == null) {
            return;
        }

        try {
            payload.copyToClipboard();
            if (trayIcon != null) {
                trayIcon.displayMessage("Windows Airdrop", payload.copiedMessage(), TrayIcon.MessageType.INFO);
            }
        } catch (Exception e) {
            e.printStackTrace();
            if (trayIcon != null) {
                trayIcon.displayMessage("Windows Airdrop", "Copy failed; see server console", TrayIcon.MessageType.ERROR);
            }
        }
    }

    private static Image createTrayImage() {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(new Color(0x2563EB));
            graphics.fillRoundRect(1, 1, 14, 14, 4, 4);
            graphics.setColor(Color.WHITE);
            graphics.fillRect(7, 3, 2, 8);
            graphics.fillPolygon(new int[] {4, 8, 12}, new int[] {7, 11, 7}, 3);
        } finally {
            graphics.dispose();
        }
        return image;
    }
}

record ReceivedUpload(String text, List<Path> files, Path directory) {
    ClipboardPayload toClipboardPayload() {
        if (!files.isEmpty()) {
            return ClipboardPayload.files(files);
        }
        return ClipboardPayload.text(Objects.requireNonNullElse(text, ""));
    }
}

final class ClipboardPayload {
    private final String text;
    private final List<Path> files;

    private ClipboardPayload(String text, List<Path> files) {
        this.text = text;
        this.files = files;
    }

    static ClipboardPayload text(String text) {
        return new ClipboardPayload(text, List.of());
    }

    static ClipboardPayload files(List<Path> files) {
        return new ClipboardPayload(null, List.copyOf(files));
    }

    String notificationTitle() {
        return files.isEmpty() ? "Text received" : "File received";
    }

    String notificationMessage() {
        if (!files.isEmpty()) {
            return files.size() == 1 ? "Click to copy " + files.getFirst().getFileName() : "Click to copy " + files.size() + " files";
        }

        String compactText = text.replaceAll("\\s+", " ").trim();
        if (compactText.length() > 80) {
            compactText = compactText.substring(0, 77) + "...";
        }
        return compactText.isEmpty() ? "Click to copy text" : "Click to copy: " + compactText;
    }

    String copiedMessage() {
        if (!files.isEmpty()) {
            return files.size() == 1 ? "Copied file to clipboard" : "Copied files to clipboard";
        }
        return "Copied text to clipboard";
    }

    void copyToClipboard() {
        if (!files.isEmpty()) {
            Toolkit.getDefaultToolkit()
                .getSystemClipboard()
                .setContents(new FileListTransferable(files), null);
            return;
        }

        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
    }
}

final class FileListTransferable implements Transferable {
    private static final DataFlavor[] FLAVORS = new DataFlavor[] {DataFlavor.javaFileListFlavor};
    private final List<File> files;

    FileListTransferable(List<Path> files) {
        this.files = files.stream()
            .map(Path::toFile)
            .toList();
    }

    @Override
    public DataFlavor[] getTransferDataFlavors() {
        return FLAVORS.clone();
    }

    @Override
    public boolean isDataFlavorSupported(DataFlavor flavor) {
        return DataFlavor.javaFileListFlavor.equals(flavor);
    }

    @Override
    public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
        if (!isDataFlavorSupported(flavor)) {
            throw new UnsupportedFlavorException(flavor);
        }

        return files;
    }
}

final class UploadSaveException extends RuntimeException {
    UploadSaveException(Throwable cause) {
        super(cause);
    }
}
