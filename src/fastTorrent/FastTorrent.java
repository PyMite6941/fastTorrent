package fastTorrent;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.KeySpec;
import java.util.*;
import java.util.Base64;
import java.util.concurrent.*;
import java.util.zip.*;

import javax.crypto.*;
import javax.crypto.spec.*;
import javax.swing.*;
import javax.swing.event.*;
import javax.swing.table.*;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.*;
import java.awt.event.*;

public class FastTorrent {

    private static final String DOWNLOADS = "downloads";
    private static final String GITHUB_API = "https://api.github.com";
    private static final int PBKDF2_ITERATIONS = 65536;
    private static final int KEY_BITS = 256;
    private static final int SALT_LEN = 16;
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;

    /* ---------- GUI transfer model ---------- */

    private static class Transfer {
        String id;
        String file;
        String type;          // download, unzip, encrypt, decrypt
        String status;        // queued, active, completed, failed
        long size;
        long downloaded;
        long uploaded;
        long startTime;
        long endTime;
        long seedTime;
        long dlTime;
        long ulTime;
        double dlSpeed;
        double ulSpeed;
        int progress;
        String error;

        Transfer(String id, String file, String type) {
            this.id = id;
            this.file = file;
            this.type = type;
            this.status = "queued";
            this.startTime = System.currentTimeMillis();
        }
    }

    private static class TransferTableModel extends AbstractTableModel {
        private final String[] columns = {
            "File", "Type", "Status", "Size", "Progress", "DL Speed", "UL Speed",
            "Start", "DL Time", "UL Time", "Seed Time"
        };
        private final java.util.List<Transfer> rows = new java.util.ArrayList<>();

        void add(Transfer t) { rows.add(0, t); fireTableRowsInserted(0, 0); }
        void update(int row, Transfer t) { rows.set(row, t); fireTableRowsUpdated(row, row); }
        Transfer get(int row) { return rows.get(row); }
        int size() { return rows.size(); }
        void clear() { rows.clear(); fireTableDataChanged(); }
        java.util.List<Transfer> all() { return new java.util.ArrayList<>(rows); }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return columns.length; }
        @Override public String getColumnName(int c) { return columns[c]; }
        @Override public Class<?> getColumnClass(int c) { return String.class; }
        @Override public boolean isCellEditable(int r, int c) { return false; }

        @Override
        public Object getValueAt(int r, int c) {
            Transfer t = rows.get(r);
            switch (c) {
                case 0: return t.file;
                case 1: return t.type;
                case 2: return t.status;
                case 3: return humanBytes(t.size);
                case 4: return t.progress + "%";
                case 5: return humanBytes((long) t.dlSpeed) + "/s";
                case 6: return humanBytes((long) t.ulSpeed) + "/s";
                case 7: return fmtTime(t.startTime);
                case 8: return fmtDur(t.dlTime);
                case 9: return fmtDur(t.ulTime);
                case 10: return fmtDur(t.seedTime);
                default: return "";
            }
        }
    }

    private static final TransferTableModel MODEL = new TransferTableModel();
    private static final Map<String, Transfer> ACTIVE = new HashMap<>();
    private static final Object ACTIVE_LOCK = new Object();

    private static String humanBytes(long b) {
        if (b < 0) return "?";
        if (b < 1024) return b + " B";
        if (b < 1048576) return String.format("%.1f KB", b / 1024.0);
        if (b < 1073741824L) return String.format("%.1f MB", b / 1048576.0);
        return String.format("%.1f GB", b / 1073741824.0);
    }

    private static String fmtTime(long ms) {
        return new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date(ms));
    }

    private static String fmtDur(long ms) {
        long s = ms / 1000;
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long sec = s % 60;
        return String.format("%02d:%02d:%02d", h, m, sec);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            printUsage();
            return;
        }
        switch (args[0]) {
            case "download" -> download(args);
            case "unzip" -> unzip(args);
            case "encrypt" -> encrypt(args);
            case "decrypt" -> decrypt(args);
            case "list" -> list(args);
            case "gui" -> launchGui();
            default -> printUsage();
        }
    }

    private static void printUsage() {
        System.out.println("fastTorrent - GitHub file fetcher with unzip + AES-256 (torrent) encryption");
        System.out.println();
        System.out.println("Commands:");
        System.out.println("  download <owner> <repo> <path> [ref] [outFile]");
        System.out.println("  unzip <zipFile> [outDir] [password]");
        System.out.println("  encrypt <file> <password> [outFile]");
        System.out.println("  decrypt <file.enc> <password> [outFile]");
        System.out.println("  list [dir]");
        System.out.println("  gui");
        System.out.println();
        System.out.println("Env: GITHUB_TOKEN (optional, raises rate limits)");
    }

    /* ---------- download ---------- */

    private static void download(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("Usage: download <owner> <repo> <path> [ref] [outFile]");
            return;
        }
        String owner = args[1];
        String repo = args[2];
        String path = args[3];
        String ref = args.length > 4 ? args[4] : null;
        String outFile = args.length > 5 ? args[5] : null;

        Files.createDirectories(Paths.get(DOWNLOADS));

        String token = System.getenv("GITHUB_TOKEN");
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .build();

        String rawRef = (ref != null) ? ref : "main";
        String rawUrl = "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + rawRef + "/" + path;
        String sha = null;
        long size = 0;

        Path out = Paths.get(DOWNLOADS, safeName((outFile != null && !outFile.isEmpty()) ? outFile : new File(path).getName()));
        Files.createDirectories(Paths.get(DOWNLOADS));
        boolean downloaded = false;

        // Stream directly to file (no full-buffer copy) for public raw URLs
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(rawUrl))
                    .header("User-Agent", "fastTorrent/1.0")
                    .GET()
                    .build();
            HttpResponse<Path> resp = client.send(req, HttpResponse.BodyHandlers.ofFile(out));
            if (resp.statusCode() == 200) {
                size = Files.size(out);
                sha = sha256Hex(Files.readAllBytes(out));
                downloaded = true;
            }
        } catch (IOException ignored) {
        }

        // Fall back to GitHub REST contents API (private repos, large files, any ref)
        if (!downloaded) {
            String apiUrl = GITHUB_API + "/repos/" + owner + "/" + repo + "/contents/" + URLEncoder.encode(path, StandardCharsets.UTF_8);
            if (ref != null) apiUrl += "?ref=" + URLEncoder.encode(ref, StandardCharsets.UTF_8);

            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "fastTorrent/1.0");
            if (token != null && !token.isBlank()) {
                rb.header("Authorization", "Bearer " + token);
            }

            HttpResponse<String> resp = client.send(rb.GET().build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                System.err.println("Download failed: HTTP " + resp.statusCode() + " " + resp.body());
                return;
            }
            String json = resp.body();
            String type = extractJsonString(json, "type");
            if (!"file".equals(type)) {
                System.err.println("Path is not a file (type=" + type + ")");
                return;
            }
            String encoding = extractJsonString(json, "encoding");
            String content = extractJsonString(json, "content");
            sha = extractJsonString(json, "sha");
            size = Long.parseLong(extractJsonString(json, "size", "0"));

            byte[] data;
            if ("base64".equals(encoding) && content != null) {
                data = Base64.getDecoder().decode(content);
            } else {
                String downloadUrl = extractJsonString(json, "download_url");
                HttpRequest dreq = HttpRequest.newBuilder()
                        .uri(URI.create(downloadUrl))
                        .header("User-Agent", "fastTorrent/1.0")
                        .GET()
                        .build();
                HttpResponse<byte[]> dresp = client.send(dreq, HttpResponse.BodyHandlers.ofByteArray());
                data = dresp.body();
            }
            Files.write(out, data);
        }

        System.out.println("Downloaded: " + out);
        System.out.println("  size: " + size + " bytes");
        System.out.println("  sha256: " + sha);
    }

    /* ---------- unzip ---------- */

    private static void unzip(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: unzip <zipFile> [outDir] [password]");
            return;
        }
        File zipFile = new File(args[1]);
        if (!zipFile.exists()) {
            System.err.println("Not found: " + zipFile);
            return;
        }
        String outDir = args.length > 2 ? args[2] : Paths.get(DOWNLOADS, zipFile.getName().replaceFirst("[.][^.]+$", "")).toString();
        String password = args.length > 3 ? args[3] : null;

        Files.createDirectories(Paths.get(outDir));

        // Collect entries first so we can pre-create dirs and extract in parallel
        java.util.List<ZipEntry> entries = new java.util.ArrayList<>();
        ZipFile zf = new ZipFile(zipFile);
        try {
            Enumeration<? extends ZipEntry> enumEntries = zf.entries();
            while (enumEntries.hasMoreElements()) {
                ZipEntry entry = enumEntries.nextElement();
                if (!entry.isDirectory()) entries.add(entry);
            }
        } finally {
            // keep zf open for extraction; close only after latch
        }

        // Pre-create all parent directories
        for (ZipEntry entry : entries) {
            Files.createDirectories(Paths.get(outDir, entry.getName()).getParent());
        }

        int[] count = {0};
        int threads = Math.min(Runtime.getRuntime().availableProcessors(), entries.size());
        if (threads < 1) threads = 1;
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        final CountDownLatch latch = new CountDownLatch(entries.size());

        for (ZipEntry entry : entries) {
            pool.submit(() -> {
                try {
                    Path entryPath = Paths.get(outDir, entry.getName());
                    try (InputStream is = zf.getInputStream(entry)) {
                        if (password != null && !password.isBlank()) {
                            // Encrypted entry: read fully, decrypt, write
                            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) entry.getSize());
                            is.transferTo(bos);
                            byte[] raw = decryptAes(bos.toByteArray(), password);
                            Files.write(entryPath, raw);
                        } else {
                            // Non-encrypted: stream directly to file (fast path)
                            try (OutputStream os = Files.newOutputStream(entryPath)) {
                                byte[] buf = new byte[32768];
                                int n;
                                while ((n = is.read(buf)) != -1) {
                                    os.write(buf, 0, n);
                                }
                            }
                        }
                    }
                    int c = count[0] + 1;
                    count[0] = c;
                    System.out.println("  extracted: " + entry.getName());
                } catch (Exception ex) {
                    System.err.println("  failed: " + entry.getName() + " -> " + ex.getMessage());
                } finally {
                    latch.countDown();
                }
            });
        }

        latch.await();
        pool.shutdown();
        pool.awaitTermination(1, TimeUnit.MINUTES);
        try { zf.close(); } catch (Exception ignored) {}
        System.out.println("Unzipped " + count[0] + " entries to " + outDir);
    }

    /* ---------- encrypt ---------- */

    private static void encrypt(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: encrypt <file> <password> [outFile]");
            return;
        }
        File in = new File(args[1]);
        if (!in.exists()) {
            System.err.println("Not found: " + in);
            return;
        }
        String password = args[2];
        String out = args.length > 3 ? args[3] : in.getPath() + ".enc";

        byte[] data = Files.readAllBytes(in.toPath());
        byte[] enc = encryptAes(data, password);
        Files.write(Paths.get(out), enc);

        System.out.println("Encrypted: " + out + " (" + enc.length + " bytes, AES-256-GCM)");
    }

    /* ---------- decrypt ---------- */

    private static void decrypt(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: decrypt <file.enc> <password> [outFile]");
            return;
        }
        File in = new File(args[1]);
        if (!in.exists()) {
            System.err.println("Not found: " + in);
            return;
        }
        String password = args[2];
        String out = args.length > 3 ? args[3] : in.getPath().replaceFirst("[.]enc$", "") + ".dec";

        byte[] enc = Files.readAllBytes(in.toPath());
        byte[] dec = decryptAes(enc, password);
        Files.write(Paths.get(out), dec);

        System.out.println("Decrypted: " + out + " (" + dec.length + " bytes)");
    }

    /* ---------- list ---------- */

    private static void list(String[] args) throws Exception {
        String dir = args.length > 1 ? args[1] : DOWNLOADS;
        File d = new File(dir);
        if (!d.exists() || !d.isDirectory()) {
            System.err.println("Not a directory: " + dir);
            return;
        }
        File[] files = d.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (File f : files) {
            System.out.printf("%12d  %s%n", f.length(), f.getName());
        }
    }

    /* ---------- crypto ---------- */

    private static byte[] encryptAes(byte[] data, String password) throws Exception {
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[SALT_LEN];
        random.nextBytes(salt);
        byte[] iv = new byte[IV_LEN];
        random.nextBytes(iv);

        SecretKey key = deriveKey(password, salt);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        GCMParameterSpec spec = new GCMParameterSpec(TAG_BITS, iv);
        cipher.init(Cipher.ENCRYPT_MODE, key, spec);
        byte[] ct = cipher.doFinal(data);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(salt);
        out.write(iv);
        out.write(ct);
        return out.toByteArray();
    }

    private static byte[] decryptAes(byte[] data, String password) throws Exception {
        if (data.length < SALT_LEN + IV_LEN) {
            throw new GeneralSecurityException("Ciphertext too short");
        }
        byte[] salt = Arrays.copyOfRange(data, 0, SALT_LEN);
        byte[] iv = Arrays.copyOfRange(data, SALT_LEN, SALT_LEN + IV_LEN);
        byte[] ct = Arrays.copyOfRange(data, SALT_LEN + IV_LEN, data.length);

        SecretKey key = deriveKey(password, salt);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        GCMParameterSpec spec = new GCMParameterSpec(TAG_BITS, iv);
        cipher.init(Cipher.DECRYPT_MODE, key, spec);
        return cipher.doFinal(ct);
    }

    private static SecretKey deriveKey(String password, byte[] salt) throws Exception {
        SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        KeySpec spec = new PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS);
        SecretKey tmp = factory.generateSecret(spec);
        return new SecretKeySpec(tmp.getEncoded(), "AES");
    }

    /* ---------- helpers ---------- */

    private static String extractJsonString(String json, String key) {
        return extractJsonString(json, key, null);
    }

    private static String extractJsonString(String json, String key, String def) {
        String pat = "\"" + key + "\"";
        int i = json.indexOf(pat);
        if (i < 0) return def;
        i = json.indexOf(':', i + pat.length());
        if (i < 0) return def;
        i++;
        while (i < json.length() && (json.charAt(i) == ' ' || json.charAt(i) == '\t' || json.charAt(i) == '\n' || json.charAt(i) == '\r')) i++;
        if (i >= json.length()) return def;
        if (json.charAt(i) == '"') {
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < json.length()) {
                char c = json.charAt(i++);
                if (c == '"') break;
                if (c == '\\' && i < json.length()) {
                    char n = json.charAt(i++);
                    switch (n) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        default -> sb.append(n);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        int end = i;
        while (end < json.length() && json.charAt(end) != ',' && json.charAt(end) != '}') end++;
        return json.substring(i, end).trim();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] h = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : h) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String safeName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /* ---------- GUI ---------- */

    private static void launchGui() {
        SwingUtilities.invokeLater(Gui::new);
    }

    private static class Gui extends JFrame {
        private final JTable table = new JTable(MODEL);
        private final DefaultListModel<String> logModel = new DefaultListModel<>();
        private final JList<String> logList = new JList<>(logModel);
        private final JLabel status = new JLabel("Ready");
        private final JLabel statsLabel = new JLabel("0 active  0 completed  0 B down  0 B up");
        private String lastDir = System.getProperty("user.dir");
        private final javax.swing.Timer refreshTimer = new javax.swing.Timer(1000, e -> refreshStats());

        Gui() {
            super("fastTorrent");
            setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
            setSize(1250, 720);
            setLocationRelativeTo(null);

            /* menu bar */
            JMenuBar menuBar = new JMenuBar();
            JMenu fileMenu = new JMenu("File");
            JMenuItem downloadItem = new JMenuItem("Download from GitHub...");
            JMenuItem unzipItem = new JMenuItem("Unzip...");
            JMenuItem encryptItem = new JMenuItem("Encrypt (AES-256)...");
            JMenuItem decryptItem = new JMenuItem("Decrypt...");
            JMenuItem clearItem = new JMenuItem("Clear completed");
            JMenuItem exitItem = new JMenuItem("Exit");

            downloadItem.addActionListener(e -> downloadGui());
            unzipItem.addActionListener(e -> unzipGui());
            encryptItem.addActionListener(e -> cryptoGui(true));
            decryptItem.addActionListener(e -> cryptoGui(false));
            clearItem.addActionListener(e -> clearCompleted());
            exitItem.addActionListener(e -> System.exit(0));

            fileMenu.add(downloadItem);
            fileMenu.add(unzipItem);
            fileMenu.addSeparator();
            fileMenu.add(encryptItem);
            fileMenu.add(decryptItem);
            fileMenu.addSeparator();
            fileMenu.add(clearItem);
            fileMenu.addSeparator();
            fileMenu.add(exitItem);
            menuBar.add(fileMenu);
            setJMenuBar(menuBar);

            /* toolbar */
            JToolBar toolBar = new JToolBar();
            toolBar.setFloatable(false);
            toolBar.setRollover(true);
            JButton btnDownload = new JButton("Download");
            JButton btnUnzip = new JButton("Unzip");
            JButton btnEncrypt = new JButton("Encrypt");
            JButton btnDecrypt = new JButton("Decrypt");
            JButton btnClear = new JButton("Clear Completed");
            btnDownload.addActionListener(e -> downloadGui());
            btnUnzip.addActionListener(e -> unzipGui());
            btnEncrypt.addActionListener(e -> cryptoGui(true));
            btnDecrypt.addActionListener(e -> cryptoGui(false));
            btnClear.addActionListener(e -> clearCompleted());
            toolBar.add(btnDownload);
            toolBar.add(btnUnzip);
            toolBar.addSeparator();
            toolBar.add(btnEncrypt);
            toolBar.add(btnDecrypt);
            toolBar.addSeparator();
            toolBar.add(btnClear);

            /* table */
            table.setRowHeight(30);
            table.setFillsViewportHeight(true);
            table.setAutoCreateRowSorter(true);
            table.getColumnModel().getColumn(0).setPreferredWidth(300);
            table.getColumnModel().getColumn(1).setPreferredWidth(75);
            table.getColumnModel().getColumn(2).setPreferredWidth(95);
            table.getColumnModel().getColumn(3).setPreferredWidth(85);
            table.getColumnModel().getColumn(4).setPreferredWidth(70);
            table.getColumnModel().getColumn(5).setPreferredWidth(95);
            table.getColumnModel().getColumn(6).setPreferredWidth(95);
            table.getColumnModel().getColumn(7).setPreferredWidth(75);
            table.getColumnModel().getColumn(8).setPreferredWidth(75);
            table.getColumnModel().getColumn(9).setPreferredWidth(75);
            table.getColumnModel().getColumn(10).setPreferredWidth(75);
            table.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
                @Override
                public Component getTableCellRendererComponent(JTable t, Object val, boolean isSel,
                                                               boolean hasFocus, int row, int col) {
                    Component c = super.getTableCellRendererComponent(t, val, isSel, hasFocus, row, col);
                    Transfer tr = MODEL.get(row);
                    if ("active".equals(tr.status)) {
                        c.setBackground(new Color(230, 245, 255));
                    } else if ("completed".equals(tr.status)) {
                        c.setBackground(new Color(235, 250, 235));
                    } else if ("failed".equals(tr.status)) {
                        c.setBackground(new Color(255, 235, 235));
                    } else {
                        c.setBackground(isSel ? t.getSelectionBackground() : t.getBackground());
                    }
                    setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
                    return c;
                }
            });
            JScrollPane tableScroll = new JScrollPane(table);
            tableScroll.setBorder(BorderFactory.createTitledBorder("Transfers"));

            /* log */
            logList.setVisibleRowCount(8);
            logList.setFixedCellWidth(120);
            logList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
            JScrollPane logScroll = new JScrollPane(logList);
            logScroll.setBorder(BorderFactory.createTitledBorder("Log"));

            /* bottom stats */
            JPanel bottom = new JPanel(new BorderLayout(8, 0));
            bottom.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
            bottom.add(status, BorderLayout.WEST);
            bottom.add(statsLabel, BorderLayout.EAST);

            /* layout */
            JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tableScroll, logScroll);
            split.setResizeWeight(0.62);
            split.setOneTouchExpandable(true);
            split.setBorder(BorderFactory.createEmptyBorder());

            add(toolBar, BorderLayout.NORTH);
            add(split, BorderLayout.CENTER);
            add(bottom, BorderLayout.SOUTH);

            refreshTimer.start();
            log("fastTorrent GUI ready.");
            setVisible(true);
        }

        private void log(String s) {
            SwingUtilities.invokeLater(() -> {
                logModel.addElement("[" + fmtTime(System.currentTimeMillis()) + "] " + s);
                if (logModel.size() > 500) logModel.remove(0);
                int idx = logModel.size() - 1;
                logList.ensureIndexIsVisible(idx);
            });
        }

        private void setStatus(String s) {
            SwingUtilities.invokeLater(() -> status.setText(s));
        }

        private void refreshStats() {
            int active = 0, completed = 0;
            long down = 0, up = 0;
            synchronized (ACTIVE_LOCK) {
                for (Transfer t : ACTIVE.values()) {
                    if ("active".equals(t.status)) active++;
                    if ("completed".equals(t.status)) completed++;
                    down += t.downloaded;
                    up += t.uploaded;
                }
            }
            final int fa = active, fc = completed;
            final long fd = down, fu = up;
            SwingUtilities.invokeLater(() ->
                statsLabel.setText(String.format("%d active  %d completed  %s down  %s up",
                    fa, fc, humanBytes(fd), humanBytes(fu))));
        }

        private void clearCompleted() {
            SwingUtilities.invokeLater(() -> {
                java.util.List<Transfer> toRemove = new java.util.ArrayList<>();
                for (int i = 0; i < MODEL.size(); i++) {
                    Transfer t = MODEL.get(i);
                    if ("completed".equals(t.status) || "failed".equals(t.status)) toRemove.add(t);
                }
                MODEL.rows.removeAll(toRemove);
                MODEL.fireTableDataChanged();
                log("Cleared " + toRemove.size() + " finished transfers.");
            });
        }

        /* ---- download ---- */
        private void downloadGui() {
            JTextField owner = new JTextField(15);
            JTextField repo = new JTextField(15);
            JTextField path = new JTextField(25);
            JTextField ref = new JTextField("main");
            JTextField out = new JTextField(15);
            Object[] msg = {
                "Owner:", owner,
                "Repo:", repo,
                "File path:", path,
                "Ref (branch/tag):", ref,
                "Output filename (optional):", out
            };
            if (JOptionPane.showConfirmDialog(this, msg, "Download from GitHub",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) {
                return;
            }
            String o = owner.getText().trim();
            String r = repo.getText().trim();
            String p = path.getText().trim();
            if (o.isEmpty() || r.isEmpty() || p.isEmpty()) {
                log("Error: owner, repo, and path are required");
                return;
            }
            String outName = out.getText().trim();
            if (outName.isEmpty()) outName = new File(p).getName();
            final String finalOutName = outName;
            Transfer t = new Transfer("dl-" + System.currentTimeMillis(), o + "/" + r + "/" + p, "download");
            t.size = -1;
            MODEL.add(t);
            synchronized (ACTIVE_LOCK) { ACTIVE.put(t.id, t); }
            log("Queued download: " + o + "/" + r + "/" + p);
            setStatus("Downloading...");
            new Thread(() -> {
                try {
                    String[] a = {"download", o, r, p, ref.getText().trim(), finalOutName};
                    download(a);
                    t.status = "completed";
                    t.endTime = System.currentTimeMillis();
                    t.progress = 100;
                    t.dlTime = t.endTime - t.startTime;
                    log("Download complete: " + finalOutName);
                    setStatus("Ready");
                } catch (Exception ex) {
                    t.status = "failed";
                    t.error = ex.getMessage();
                    log("Download failed: " + ex.getMessage());
                    setStatus("Ready");
                } finally {
                    synchronized (ACTIVE_LOCK) { ACTIVE.remove(t.id); }
                }
            }).start();
        }

        /* ---- unzip ---- */
        private void unzipGui() {
            JFileChooser chooser = new JFileChooser(lastDir);
            chooser.setDialogTitle("Select ZIP to unzip");
            chooser.setFileFilter(new FileNameExtensionFilter("ZIP archives", "zip"));
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            File zipFile = chooser.getSelectedFile();
            lastDir = zipFile.getParentFile().getAbsolutePath();

            JPasswordField pw = new JPasswordField(15);
            JTextField outDir = new JTextField(20);
            Object[] msg = {
                "ZIP file:", zipFile.getAbsolutePath(),
                "Output dir:", outDir,
                "Password (optional):", pw
            };
            if (JOptionPane.showConfirmDialog(this, msg, "Unzip",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) {
                return;
            }
            String od = outDir.getText().trim();
            if (od.isEmpty()) od = zipFile.getParent() + "/" + zipFile.getName().replaceFirst("[.][^.]+$", "");
            final String outDirFinal = od;
            String pass = new String(pw.getPassword());
            Transfer t = new Transfer("uz-" + System.currentTimeMillis(), zipFile.getName(), "unzip");
            t.size = zipFile.length();
            MODEL.add(t);
            synchronized (ACTIVE_LOCK) { ACTIVE.put(t.id, t); }
            log("Queued unzip: " + zipFile.getName());
            setStatus("Unzipping...");
            new Thread(() -> {
                try {
                    String[] a = {"unzip", zipFile.getAbsolutePath(), outDirFinal,
                            pass.isBlank() ? null : pass};
                    unzip(a);
                    t.status = "completed";
                    t.endTime = System.currentTimeMillis();
                    t.progress = 100;
                    t.dlTime = t.endTime - t.startTime;
                    log("Unzip complete: " + outDirFinal);
                    setStatus("Ready");
                } catch (Exception ex) {
                    t.status = "failed";
                    t.error = ex.getMessage();
                    log("Unzip failed: " + ex.getMessage());
                    setStatus("Ready");
                } finally {
                    synchronized (ACTIVE_LOCK) { ACTIVE.remove(t.id); }
                }
            }).start();
        }

        /* ---- encrypt / decrypt ---- */
        private void cryptoGui(boolean encrypt) {
            JFileChooser chooser = new JFileChooser(lastDir);
            chooser.setDialogTitle(encrypt ? "Select file to encrypt" : "Select .enc file to decrypt");
            if (!encrypt) {
                chooser.setFileFilter(new FileNameExtensionFilter("Encrypted files", "enc"));
            }
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            File inFile = chooser.getSelectedFile();
            lastDir = inFile.getParentFile().getAbsolutePath();

            JPasswordField pw = new JPasswordField(15);
            JTextField outFile = new JTextField(25);
            Object[] msg = {
                "File:", inFile.getAbsolutePath(),
                "Password:", pw,
                "Output file (optional):", outFile
            };
            if (JOptionPane.showConfirmDialog(this, msg, encrypt ? "Encrypt" : "Decrypt",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) {
                return;
            }
            String pass = new String(pw.getPassword());
            if (pass.isBlank()) {
                log("Error: password is required");
                return;
            }
            String out = outFile.getText().trim();
            String[] a = encrypt
                    ? new String[]{"encrypt", inFile.getAbsolutePath(), pass,
                            out.isBlank() ? null : out}
                    : new String[]{"decrypt", inFile.getAbsolutePath(), pass,
                            out.isBlank() ? null : out};
            Transfer t = new Transfer(encrypt ? "en-" : "de-" + System.currentTimeMillis(),
                    inFile.getName(), encrypt ? "encrypt" : "decrypt");
            t.size = inFile.length();
            MODEL.add(t);
            synchronized (ACTIVE_LOCK) { ACTIVE.put(t.id, t); }
            log("Queued " + (encrypt ? "encrypt" : "decrypt") + ": " + inFile.getName());
            setStatus(encrypt ? "Encrypting..." : "Decrypting...");
            new Thread(() -> {
                try {
                    if (encrypt) encrypt(a); else decrypt(a);
                    t.status = "completed";
                    t.endTime = System.currentTimeMillis();
                    t.progress = 100;
                    File outF = new File(out.isBlank() ?
                            (encrypt ? inFile.getPath() + ".enc" : inFile.getPath().replaceFirst("[.]enc$", "") + ".dec")
                            : out);
                    t.downloaded = outF.length();
                    t.dlTime = t.endTime - t.startTime;
                    log((encrypt ? "Encrypt" : "Decrypt") + " complete: " + outF.getName());
                    setStatus("Ready");
                } catch (Exception ex) {
                    t.status = "failed";
                    t.error = ex.getMessage();
                    log((encrypt ? "Encrypt" : "Decrypt") + " failed: " + ex.getMessage());
                    setStatus("Ready");
                } finally {
                    synchronized (ACTIVE_LOCK) { ACTIVE.remove(t.id); }
                }
            }).start();
        }

        /* ---- list ---- */
        private void listGui() {
            JFileChooser chooser = new JFileChooser(lastDir);
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            chooser.setDialogTitle("Select directory to list");
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            File dir = chooser.getSelectedFile();
            lastDir = dir.getAbsolutePath();
            setStatus("Listing...");
            new Thread(() -> {
                try {
                    String[] a = {"list", dir.getAbsolutePath()};
                    FastTorrent.list(a);
                    setStatus("Ready");
                } catch (Exception ex) {
                    log("List failed: " + ex.getMessage());
                    setStatus("Ready");
                }
            }).start();
        }
    }
}
