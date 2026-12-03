package net.dpbr.onda;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Verifica as releases do GitHub e deixa o APK novo pronto para instalação.
 * A verificação é silenciosa: falhas de rede não interrompem a chamada nem o app.
 */
final class UpdateManager {
    private static final String TAG = "OndaUpdate";
    private static final String MANIFEST_URL =
        "https://onda.dpbr.net/updates/android.json";
    private static final String RELEASES_URL =
        "https://api.github.com/repos/raiancollyn/ondaMobile/releases/latest";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final String PREFS = "onda.updates";
    private static final String KEY_SKIPPED = "skipped";

    private final Activity activity;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SharedPreferences preferences;
    private final DownloadManager downloadManager;

    private long downloadId = -1L;
    private String downloadFileName;
    private boolean awaitingInstallPermission;
    private String pendingUrl;
    private String pendingTag;

    private final BroadcastReceiver downloadReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null ||
                !DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())) {
                return;
            }

            long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
            if (downloadId < 0 || id != downloadId) {
                return;
            }

            try {
                DownloadManager.Query query = new DownloadManager.Query().setFilterById(id);
                try (Cursor cursor = downloadManager.query(query)) {
                    if (cursor == null || !cursor.moveToFirst()) {
                        return;
                    }

                    int status = cursor.getInt(
                        cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                    if (status != DownloadManager.STATUS_SUCCESSFUL) {
                        Toast.makeText(activity, "Não foi possível baixar a atualização.",
                            Toast.LENGTH_LONG).show();
                        resetDownload();
                        return;
                    }
                }

                File file = downloadedFile();
                if (file != null && file.isFile() && file.length() > 0) {
                    handleDownloadedApk(file);
                } else {
                    Uri uri = downloadManager.getUriForDownloadedFile(id);
                    if (uri != null) {
                        install(uri);
                    } else {
                        Toast.makeText(activity, "O APK baixado não foi encontrado.",
                            Toast.LENGTH_LONG).show();
                    }
                }
            } catch (Exception error) {
                Log.w(TAG, "Falha ao concluir o download da atualização.", error);
                Toast.makeText(activity, "Não foi possível instalar a atualização.",
                    Toast.LENGTH_LONG).show();
            } finally {
                resetDownload();
            }
        }
    };

    UpdateManager(Activity activity) {
        this.activity = activity;
        this.preferences = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.downloadManager =
            (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);

        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        // Broadcast do sistema: entregue mesmo com o receptor não exportado.
        ContextCompat.registerReceiver(
            activity,
            downloadReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    void checkForUpdates(boolean manual) {
        Log.i(TAG, "Verificando atualizações. Versão atual: " + currentVersion());
        executor.execute(() -> {
            Release release = fetchManifestRelease();
            if (release == null) {
                release = fetchLatestRelease();
            }
            if (release == null) {
                return;
            }

            String current = currentVersion();
            Log.i(TAG, "Última versão encontrada: " + release.tag);
            if (compareVersions(release.tag, current) <= 0) {
                Log.i(TAG, "Já está na versão mais recente.");
                return;
            }

            if (release.tag.equals(preferences.getString(KEY_SKIPPED, ""))) {
                Log.i(TAG, "Versão ignorada pelo usuário: " + release.tag);
                return;
            }

            Log.i(TAG, "Atualização disponível: " + release.tag);
            Release available = release;
            mainHandler.post(() -> showUpdateDialog(available));
        });
    }

    void onResume() {
        if (!awaitingInstallPermission || pendingUrl == null) {
            return;
        }

        if (!canInstallPackages()) {
            return;
        }

        awaitingInstallPermission = false;
        String url = pendingUrl;
        String tag = pendingTag;
        pendingUrl = null;
        pendingTag = null;
        startDownload(url, tag);
    }

    void destroy() {
        executor.shutdownNow();
        try {
            activity.unregisterReceiver(downloadReceiver);
        } catch (Exception ignored) {
            // O receiver já foi removido com a activity.
        }
    }

    private Release fetchManifestRelease() {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(MANIFEST_URL);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(10_000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "Onda-Android");

            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }

            StringBuilder body = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    body.append(line);
                }
            }

            JSONObject manifest = new JSONObject(body.toString());
            String version = manifest.optString("version", "").trim();
            String apkUrl = manifest.optString("url", "").trim();
            if (version.isEmpty() || !apkUrl.startsWith("https://")) {
                Log.i(TAG, "Manifesto de atualização inválido.");
                return null;
            }

            if (!version.startsWith("v") && !version.startsWith("V")) {
                version = "v" + version;
            }
            return new Release(version, apkUrl);
        } catch (Exception error) {
            Log.i(TAG, "Manifesto indisponível; usando GitHub: " + error.getMessage());
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private Release fetchLatestRelease() {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(RELEASES_URL);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(10_000);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "Onda-Android");

            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }

            StringBuilder body = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    body.append(line);
                }
            }

            JSONObject release = new JSONObject(body.toString());
            String tag = release.optString("tag_name", "").trim();
            if (tag.isEmpty()) {
                return null;
            }

            String apkUrl = null;
            JSONArray assets = release.optJSONArray("assets");
            if (assets != null) {
                for (int index = 0; index < assets.length(); index++) {
                    JSONObject asset = assets.optJSONObject(index);
                    if (asset == null) {
                        continue;
                    }

                    String name = asset.optString("name", "");
                    String assetUrl = asset.optString("browser_download_url", "");
                    if (name.endsWith(".apk") && !assetUrl.isEmpty()) {
                        apkUrl = assetUrl;
                        if (name.contains(tag)) {
                            break;
                        }
                    }
                }
            }

            return apkUrl == null ? null : new Release(tag, apkUrl);
        } catch (Exception error) {
            Log.i(TAG, "Não foi possível verificar atualizações: " + error.getMessage());
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private void showUpdateDialog(Release release) {
        if (activity.isFinishing() ||
            (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed())) {
            return;
        }

        new AlertDialog.Builder(activity)
            .setTitle("Atualização disponível")
            .setMessage("A versão " + release.tag + " do Onda está disponível.\n\n"
                + "Você está usando a versão " + currentVersion() + ".")
            .setPositiveButton("Atualizar", (dialog, which) -> requestDownload(release))
            .setNegativeButton("Depois", (dialog, which) ->
                preferences.edit().putString(KEY_SKIPPED, release.tag).apply())
            .show();
    }

    private void requestDownload(Release release) {
        if (!canInstallPackages()) {
            awaitingInstallPermission = true;
            pendingUrl = release.url;
            pendingTag = release.tag;

            new AlertDialog.Builder(activity)
                .setTitle("Permitir instalação")
                .setMessage("Para instalar a atualização, permita que o Onda instale "
                    + "aplicativos desconhecidos nas configurações do Android.")
                .setPositiveButton("Abrir configurações", (dialog, which) -> {
                    try {
                        Intent intent = new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(intent);
                    } catch (Exception error) {
                        Toast.makeText(activity,
                            "Abra as configurações e permita a instalação pelo Onda.",
                            Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Cancelar", (dialog, which) -> {
                    awaitingInstallPermission = false;
                    pendingUrl = null;
                    pendingTag = null;
                })
                .show();
            return;
        }

        startDownload(release.url, release.tag);
    }

    private void startDownload(String url, String tag) {
        if (url == null || tag == null || downloadManager == null) {
            return;
        }

        try {
            String fileName = "Onda-" + tag.replaceAll("[^A-Za-z0-9._-]", "-") + ".apk";
            File directory = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (directory == null) {
                directory = activity.getCacheDir();
            }

            File target = new File(directory, fileName);
            if (target.exists()) {
                // O DownloadManager pode recusar um destino já existente.
                // Se não for possível apagar, o receiver usa a URI do sistema.
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }

            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setTitle("Atualização do Onda " + tag);
            request.setDescription("Baixando a nova versão do Onda...");
            request.setMimeType(APK_MIME);
            request.setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(
                activity, Environment.DIRECTORY_DOWNLOADS, fileName);
            request.setAllowedOverMetered(true);
            request.setAllowedOverRoaming(false);

            downloadFileName = fileName;
            downloadId = downloadManager.enqueue(request);
            Toast.makeText(activity,
                "Baixando a atualização. Você poderá instalar quando terminar.",
                Toast.LENGTH_LONG).show();
        } catch (Exception error) {
            Log.w(TAG, "Falha ao iniciar o download da atualização.", error);
            Toast.makeText(activity, "Não foi possível baixar a atualização.",
                Toast.LENGTH_LONG).show();
        }
    }

    private File downloadedFile() {
        if (downloadFileName == null) {
            return null;
        }

        File directory = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        return directory == null ? null : new File(directory, downloadFileName);
    }

    /**
     * Confere a assinatura antes de abrir o instalador. Uma troca de chave faria
     * o Android recusar a instalação com uma mensagem genérica; aqui explicamos o
     * que fazer e deixamos o APK salvo para depois da desinstalação.
     */
    private void handleDownloadedApk(File file) {
        executor.execute(() -> {
            if (hasMatchingSignature(file)) {
                mainHandler.post(() -> install(file));
                return;
            }

            String savedName = exportToPublicDownloads(file);
            mainHandler.post(() -> showReinstallDialog(savedName));
        });
    }

    private boolean hasMatchingSignature(File apk) {
        try {
            PackageManager manager = activity.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28
                ? PackageManager.GET_SIGNING_CERTIFICATES
                : PackageManager.GET_SIGNATURES;
            PackageInfo installed = manager.getPackageInfo(activity.getPackageName(), flags);
            PackageInfo candidate = manager.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (candidate == null) {
                // Sem acesso ao pacote, deixa o instalador do Android decidir.
                return true;
            }

            Set<String> current = signatureDigests(installed);
            Set<String> downloaded = signatureDigests(candidate);
            if (current.isEmpty() || downloaded.isEmpty()) {
                return true;
            }

            return current.equals(downloaded);
        } catch (Exception error) {
            Log.w(TAG, "Não foi possível comparar a assinatura do APK baixado.", error);
            return true;
        }
    }

    private static Set<String> signatureDigests(PackageInfo info) {
        Set<String> digests = new HashSet<>();
        Signature[] signatures = null;
        if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
            signatures = info.signingInfo.getApkContentsSigners();
        }
        if (signatures == null) {
            signatures = info.signatures;
        }
        if (signatures == null) {
            return digests;
        }

        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            for (Signature signature : signatures) {
                byte[] hash = sha256.digest(signature.toByteArray());
                StringBuilder text = new StringBuilder(hash.length * 2);
                for (byte value : hash) {
                    text.append(String.format(Locale.US, "%02x", value & 0xff));
                }
                digests.add(text.toString());
            }
        } catch (Exception error) {
            Log.w(TAG, "Não foi possível calcular a assinatura do pacote.", error);
        }

        return digests;
    }

    private void showReinstallDialog(String savedName) {
        if (activity.isFinishing() ||
            (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed())) {
            return;
        }

        StringBuilder message = new StringBuilder()
            .append("Esta atualização usa uma nova chave de assinatura, e o Android ")
            .append("não consegue instalá-la por cima da versão atual.\n\n");

        if (savedName != null) {
            message.append("O APK novo já foi salvo em Downloads como ")
                .append(savedName)
                .append(".\n\nToque em Desinstalar e depois abra esse arquivo para instalar.\n\n");
        } else {
            message.append("Desinstale o Onda e instale a versão nova pelo site ")
                .append("(onda.dpbr.net/download/android).\n\n");
        }

        message.append("Suas salas e mensagens continuam no servidor; apenas seu nome ")
            .append("e avatar voltam ao padrão.");

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
            .setTitle("Reinstalação necessária")
            .setMessage(message.toString())
            .setNegativeButton("Agora não", null);

        if (savedName != null) {
            builder.setPositiveButton("Desinstalar", (dialog, which) -> requestUninstall());
        } else {
            builder.setPositiveButton("Abrir site", (dialog, which) -> openDownloadPage());
        }

        builder.show();
    }

    private void requestUninstall() {
        try {
            Intent intent = new Intent(
                Intent.ACTION_DELETE,
                Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
        } catch (Exception error) {
            Toast.makeText(activity,
                "Desinstale o Onda pelas configurações do Android.",
                Toast.LENGTH_LONG).show();
        }
    }

    private void openDownloadPage() {
        try {
            Intent intent = new Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://onda.dpbr.net/download/android"));
            activity.startActivity(intent);
        } catch (Exception error) {
            Toast.makeText(activity,
                "Abra onda.dpbr.net/download/android no navegador.",
                Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Copia o APK para a pasta pública Downloads (Android 10+) para que ele
     * sobreviva à desinstalação. Retorna o nome final do arquivo ou null.
     */
    private String exportToPublicDownloads(File apk) {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }

        Uri target = null;
        ContentResolver resolver = activity.getContentResolver();
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, apk.getName());
            values.put(MediaStore.Downloads.MIME_TYPE, APK_MIME);
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.Downloads.IS_PENDING, 1);

            target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) {
                return null;
            }

            try (InputStream input = new FileInputStream(apk);
                 OutputStream output = resolver.openOutputStream(target)) {
                if (output == null) {
                    return null;
                }

                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) > 0) {
                    output.write(buffer, 0, read);
                }
            }

            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(target, ready, null, null);

            try (Cursor cursor = resolver.query(
                target,
                new String[] { MediaStore.Downloads.DISPLAY_NAME },
                null,
                null,
                null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    String name = cursor.getString(0);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }

            return apk.getName();
        } catch (Exception error) {
            Log.w(TAG, "Não foi possível copiar o APK para a pasta Downloads.", error);
            if (target != null) {
                try {
                    resolver.delete(target, null, null);
                } catch (Exception ignored) {
                    // O item pendente não chega a aparecer para o usuário.
                }
            }
            return null;
        }
    }

    private void install(File file) {
        try {
            Uri uri = FileProvider.getUriForFile(
                activity,
                activity.getPackageName() + ".fileprovider",
                file);
            install(uri);
        } catch (Exception error) {
            Log.w(TAG, "Não foi possível expor o APK para o instalador.", error);
            Toast.makeText(activity, "Não foi possível abrir o instalador.",
                Toast.LENGTH_LONG).show();
        }
    }

    private void install(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception error) {
            Log.w(TAG, "Não foi possível iniciar o instalador do Android.", error);
            Toast.makeText(activity, "Não foi possível abrir o instalador.",
                Toast.LENGTH_LONG).show();
        }
    }

    private boolean canInstallPackages() {
        if (Build.VERSION.SDK_INT < 26) {
            return true;
        }

        return activity.getPackageManager().canRequestPackageInstalls();
    }

    private String currentVersion() {
        try {
            PackageInfo info = activity.getPackageManager()
                .getPackageInfo(activity.getPackageName(), 0);
            return info.versionName == null ? "0" : info.versionName;
        } catch (Exception error) {
            return "0";
        }
    }

    private void resetDownload() {
        downloadId = -1L;
        downloadFileName = null;
    }

    private static int compareVersions(String left, String right) {
        String[] leftParts = normalizeVersion(left).split("\\.");
        String[] rightParts = normalizeVersion(right).split("\\.");
        int length = Math.max(leftParts.length, rightParts.length);

        for (int index = 0; index < length; index++) {
            int leftValue = index < leftParts.length ? parseVersionPart(leftParts[index]) : 0;
            int rightValue = index < rightParts.length ? parseVersionPart(rightParts[index]) : 0;
            if (leftValue != rightValue) {
                return Integer.compare(leftValue, rightValue);
            }
        }

        return 0;
    }

    private static String normalizeVersion(String value) {
        String normalized = value == null ? "0" : value.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            normalized = normalized.substring(1);
        }

        return normalized.isEmpty() ? "0" : normalized.toLowerCase(Locale.ROOT);
    }

    private static int parseVersionPart(String value) {
        try {
            String digits = value.replaceAll("[^0-9].*$", "");
            return digits.isEmpty() ? 0 : Integer.parseInt(digits);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static final class Release {
        final String tag;
        final String url;

        Release(String tag, String url) {
            this.tag = tag;
            this.url = url;
        }
    }
}
