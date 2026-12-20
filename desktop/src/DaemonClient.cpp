#include "DaemonClient.h"

#include <QClipboard>
#include <QCoreApplication>
#include <QDateTime>
#include <QDesktopServices>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QGuiApplication>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QProcess>
#include <QStandardPaths>
#include <QUrl>
#include <QUrlQuery>
#include <QUuid>

DaemonClient::DaemonClient(const QString &apiBase, QObject *parent)
    : QObject(parent), m_apiBase(apiBase) {
    m_pollTimer.setInterval(1500);
    connect(&m_pollTimer, &QTimer::timeout, this, &DaemonClient::refresh);
    m_pollTimer.start();

    m_countdownTimer.setInterval(200);
    connect(&m_countdownTimer, &QTimer::timeout, this, [this]() {
        if (!m_discoverable || m_discoverableDeadlineMs <= 0) {
            m_countdownTimer.stop();
            return;
        }
        const qint64 remMs = m_discoverableDeadlineMs - QDateTime::currentMSecsSinceEpoch();
        const int remSec = remMs > 0 ? static_cast<int>((remMs + 999) / 1000) : 0;
        if (remSec != m_discoverableExpiresIn) {
            m_discoverableExpiresIn = remSec;
            if (remSec <= 0) {
                m_discoverable = false;
                m_discoverableDeadlineMs = 0;
                m_countdownTimer.stop();
            }
            emit discoverableChanged();
        }
    });

    m_toastTimer.setSingleShot(true);
    m_toastTimer.setInterval(3200);
    connect(&m_toastTimer, &QTimer::timeout, this, [this]() {
        m_toastMessage.clear();
        emit toastChanged();
    });

    loadApiToken();
    refresh();
    refreshFiles();
}

DaemonClient::~DaemonClient() {
    clearPdfPreview();
}

void DaemonClient::loadApiToken() {
    const QString envTok = qEnvironmentVariable("VALISE_API_TOKEN").trimmed();
    if (!envTok.isEmpty()) {
        m_apiToken = envTok;
        return;
    }
    QString dataDir = qEnvironmentVariable("VALISE_DATA_DIR").trimmed();
    if (dataDir.isEmpty()) {
        const QString xdg = qEnvironmentVariable("XDG_DATA_HOME").trimmed();
        dataDir = xdg.isEmpty()
            ? (QDir::homePath() + QStringLiteral("/.local/share/valise"))
            : (xdg + QStringLiteral("/valise"));
    }
    QFile f(QDir(dataDir).filePath(QStringLiteral("api.token")));
    if (f.open(QIODevice::ReadOnly | QIODevice::Text)) {
        const QString tok = QString::fromUtf8(f.readAll()).trimmed();
        if (!tok.isEmpty()) {
            m_apiToken = tok;
        }
    }
}

QNetworkRequest DaemonClient::makeRequest(const QUrl &url) {
    if (m_apiToken.isEmpty()) {
        loadApiToken();
    }
    QNetworkRequest req(url);
    if (!m_apiToken.isEmpty()) {
        req.setRawHeader("Authorization", QByteArray("Bearer ") + m_apiToken.toUtf8());
    }
    return req;
}

void DaemonClient::setToast(const QString &msg) {
    m_toastMessage = msg;
    emit toastChanged();
    m_toastTimer.start();
}

void DaemonClient::startLocalDaemon() {
    QStringList candidates = {
        QStandardPaths::findExecutable(QStringLiteral("valise")),
        QDir::homePath() + QStringLiteral("/.local/bin/valise"),
        QCoreApplication::applicationDirPath() + QStringLiteral("/../../core/target/release/valise"),
        QCoreApplication::applicationDirPath() + QStringLiteral("/../../core/target/debug/valise")
    };
    QString bin;
    for (const auto &c : candidates) {
        if (!c.isEmpty() && QFileInfo::exists(c) && QFileInfo(c).isExecutable()) {
            bin = c;
            break;
        }
    }
    if (bin.isEmpty()) {
        setToast(QStringLiteral("Valise daemon binary not found"));
        return;
    }
    if (QProcess::startDetached(bin, {QStringLiteral("daemon")})) {
        QTimer::singleShot(700, this, [this]() {
            refresh();
            refreshFiles();
        });
    }
}

void DaemonClient::refresh() {
    QNetworkRequest req = makeRequest(QUrl(m_apiBase + QStringLiteral("/api/status")));
    auto *reply = m_nam.get(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        reply->deleteLater();
        if (reply->error() != QNetworkReply::NoError) {
            const int statusCode = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
            if (statusCode == 401) {
                loadApiToken();
            }
            ++m_failedPolls;
            if (!m_triedAutoStart && m_failedPolls >= 3) {
                m_triedAutoStart = true;
                startLocalDaemon();
            }
            if (m_connected) {
                m_connected = false;
                emit stateChanged();
            }
            return;
        }
        m_failedPolls = 0;
        const auto doc = QJsonDocument::fromJson(reply->readAll());
        if (!doc.isObject()) return;
        const auto obj = doc.object();

        const bool wasConnected = m_connected;
        m_connected = true;
        m_deviceId = obj.value(QStringLiteral("device_id")).toString();
        m_formattedId = obj.value(QStringLiteral("formatted_id")).toString();
        m_deviceName = obj.value(QStringLiteral("device_name")).toString();
        m_vaultRoot = obj.value(QStringLiteral("vault_root")).toString();
        m_vaultKeyFingerprint = obj.value(QStringLiteral("vault_key_fp")).toString();
        m_blindAnchor = obj.value(QStringLiteral("blind_anchor")).toBool(false);
        m_syncPort = obj.value(QStringLiteral("sync_port")).toInt(47747);
        const bool serverDisc = obj.value(QStringLiteral("discoverable")).toBool(false);
        const int serverExp = obj.value(QStringLiteral("discoverable_expires_in_secs")).toInt(0);
        const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
        bool discChanged = false;
        if (serverDisc != m_discoverable) {
            m_discoverable = serverDisc;
            if (serverDisc && serverExp > 0) {
                m_discoverableExpiresIn = serverExp;
                m_discoverableDeadlineMs = nowMs + static_cast<qint64>(serverExp) * 1000;
                m_countdownTimer.start();
            } else {
                m_discoverableExpiresIn = 0;
                m_discoverableDeadlineMs = 0;
                m_countdownTimer.stop();
            }
            discChanged = true;
        } else if (serverDisc && serverExp > 0) {
            if (!m_countdownTimer.isActive() || qAbs(serverExp - m_discoverableExpiresIn) > 2) {
                m_discoverableExpiresIn = serverExp;
                m_discoverableDeadlineMs = nowMs + static_cast<qint64>(serverExp) * 1000;
                m_countdownTimer.start();
                discChanged = true;
            }
        } else if (!serverDisc && (m_discoverableExpiresIn != 0 || m_countdownTimer.isActive())) {
            m_discoverableExpiresIn = 0;
            m_discoverableDeadlineMs = 0;
            m_countdownTimer.stop();
            discChanged = true;
        }
        if (discChanged) {
            emit discoverableChanged();
        }

        m_localIps.clear();
        for (const auto &v : obj.value(QStringLiteral("local_ips")).toArray()) {
            m_localIps.append(v.toString());
        }

        const bool wasSyncing = m_progress.value(QStringLiteral("active")).toBool();
        m_progress = obj.value(QStringLiteral("progress")).toObject().toVariantMap();
        const bool nowSyncing = m_progress.value(QStringLiteral("active")).toBool();
        const int targetInterval = nowSyncing ? 450 : 1500;
        if (m_pollTimer.interval() != targetInterval) {
            m_pollTimer.setInterval(targetInterval);
        }
        m_wifiDirect = obj.value(QStringLiteral("wifi_direct")).toObject().toVariantMap();
        emit stateChanged();

        const auto nextHealth = obj.value(QStringLiteral("sync_health")).toObject().toVariantMap();
        QStringList nextPendingPaths;
        for (const auto &v : obj.value(QStringLiteral("sync_health")).toObject().value(QStringLiteral("pending_paths")).toArray()) {
            nextPendingPaths.append(v.toString());
        }
        if (nextHealth != m_syncHealth || nextPendingPaths != m_pendingPaths) {
            m_syncHealth = nextHealth;
            m_pendingPaths = nextPendingPaths;
            emit syncHealthChanged();
        }

        bool needFilesRefresh = !wasConnected || (wasSyncing && !nowSyncing) || ((++m_pollCount % 2) == 0);

        // Only emit list change signals when content actually changed (prevents Repeater from destroying buttons mid-click!)
        const auto nextFolders = obj.value(QStringLiteral("folders")).toArray().toVariantList();
        if (nextFolders != m_folders) {
            m_folders = nextFolders;
            emit foldersChanged();
            needFilesRefresh = true;
        }

        const auto nextTrusted = obj.value(QStringLiteral("trusted_peers")).toArray().toVariantList();
        if (nextTrusted != m_trustedPeers) {
            m_trustedPeers = nextTrusted;
            emit trustedPeersChanged();
        }

        // Normalize discovered_peers by ignoring volatile `last_seen` timestamps so Pair buttons stay rock-solid!
        QVariantList nextDiscovered;
        for (const auto &v : obj.value(QStringLiteral("discovered_peers")).toArray()) {
            auto m = v.toObject().toVariantMap();
            m.remove(QStringLiteral("last_seen"));
            nextDiscovered.append(m);
        }
        if (nextDiscovered != m_discoveredPeers) {
            m_discoveredPeers = nextDiscovered;
            emit discoveredPeersChanged();
        }

        QVariantList nextPending;
        for (const auto &v : obj.value(QStringLiteral("pending_pairs")).toArray()) {
            auto m = v.toObject().toVariantMap();
            m.remove(QStringLiteral("seen_at"));
            nextPending.append(m);
        }
        if (nextPending != m_pendingPairs) {
            m_pendingPairs = nextPending;
            emit pendingPairsChanged();
        }

        const auto nextConflicts = obj.value(QStringLiteral("conflicts")).toArray().toVariantList();
        if (nextConflicts != m_conflicts) {
            m_conflicts = nextConflicts;
            emit conflictsChanged();
        }

        const auto nextTrash = obj.value(QStringLiteral("trash")).toArray().toVariantList();
        if (nextTrash != m_trash) {
            m_trash = nextTrash;
            emit trashChanged();
        }

        const auto nextEvents = obj.value(QStringLiteral("events")).toArray().toVariantList();
        if (nextEvents != m_events) {
            m_events = nextEvents;
            emit eventsChanged();
            needFilesRefresh = true;
        }

        if (needFilesRefresh) {
            refreshFiles();
        }
    });
}

void DaemonClient::refreshFiles() {
    QUrl url(m_apiBase + QStringLiteral("/api/files"));
    QUrlQuery q;
    if (!m_currentPath.isEmpty()) q.addQueryItem(QStringLiteral("path"), m_currentPath);
    if (!m_searchQuery.trimmed().isEmpty()) q.addQueryItem(QStringLiteral("q"), m_searchQuery.trimmed());
    url.setQuery(q);

    auto *reply = m_nam.get(makeRequest(url));
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        reply->deleteLater();
        if (reply->error() != QNetworkReply::NoError) {
            if (reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() == 401) {
                loadApiToken();
            }
            return;
        }
        const auto doc = QJsonDocument::fromJson(reply->readAll());
        if (!doc.isObject()) return;
        const auto obj = doc.object();
        const auto nextEntries = obj.value(QStringLiteral("entries")).toArray().toVariantList();
        if (nextEntries != m_fileEntries) {
            m_fileEntries = nextEntries;
            emit filesChanged();
        }
    });
}

void DaemonClient::browsePath(const QString &relPath) {
    QString clean = relPath;
    while (clean.startsWith(QLatin1Char('/'))) clean.remove(0, 1);
    while (clean.endsWith(QLatin1Char('/'))) clean.chop(1);
    if (clean != m_currentPath) {
        if (m_historyIdx >= 0 && m_historyIdx + 1 < m_history.size()) {
            m_history = m_history.mid(0, m_historyIdx + 1);
        }
        m_history.append(clean);
        if (m_history.size() > 64) {
            m_history.removeFirst();
        }
        m_historyIdx = m_history.size() - 1;
    }
    m_currentPath = clean;
    m_searchQuery.clear();
    emit filesChanged();
    refreshFiles();
}

void DaemonClient::navigateUp() {
    if (m_currentPath.isEmpty()) return;
    const int idx = m_currentPath.lastIndexOf('/');
    const QString parent = (idx > 0) ? m_currentPath.left(idx) : QString();
    browsePath(parent);
}

void DaemonClient::goBack() {
    if (!canGoBack()) return;
    m_historyIdx--;
    m_currentPath = m_history.at(m_historyIdx);
    m_searchQuery.clear();
    emit filesChanged();
    refreshFiles();
}

void DaemonClient::goForward() {
    if (!canGoForward()) return;
    m_historyIdx++;
    m_currentPath = m_history.at(m_historyIdx);
    m_searchQuery.clear();
    emit filesChanged();
    refreshFiles();
}

void DaemonClient::setSearchQuery(const QString &q) {
    if (m_searchQuery == q) return;
    m_searchQuery = q;
    emit filesChanged();
    refreshFiles();
}

void DaemonClient::createFolder(const QString &name) {
    const QString clean = name.trimmed();
    if (clean.isEmpty()) return;
    const QString rel = m_currentPath.isEmpty() ? clean : (m_currentPath + QStringLiteral("/") + clean);
    postJson(QStringLiteral("/api/files/mkdir"),
             {{QStringLiteral("rel_path"), rel}},
             QStringLiteral("Created folder ") + clean,
             true);
}

void DaemonClient::pickAndImportFiles() {
    m_picker.openFiles(
        QStringLiteral("Include Files in Valise"),
        QDir::homePath(),
        true,
        [this](const QStringList &files) {
            if (files.isEmpty()) return;
            postJson(QStringLiteral("/api/files/import"),
                     {{QStringLiteral("target_dir"), m_currentPath},
                      {QStringLiteral("source_paths"), files}},
                     QStringLiteral("Including ") + QString::number(files.size()) +
                         (files.size() == 1 ? QStringLiteral(" file…") : QStringLiteral(" files…")),
                     true);
            QTimer::singleShot(150, this, [this]() { refresh(); refreshFiles(); });
            QTimer::singleShot(500, this, [this]() { refresh(); refreshFiles(); });
        });
}

void DaemonClient::pickAndImportFolder() {
    m_picker.openFolders(
        QStringLiteral("Include Folder in Valise"),
        QDir::homePath(),
        false,
        [this](const QStringList &dirs) {
            if (dirs.isEmpty()) return;
            importFolderPath(dirs.first());
        });
}

void DaemonClient::importFolderPath(const QString &dirPath) {
    QString clean = dirPath.trimmed();
    while (clean.size() > 1 && clean.endsWith(QLatin1Char('/'))) {
        clean.chop(1);
    }
    if (clean.isEmpty() || !QFileInfo(clean).isDir()) {
        setToast(QStringLiteral("Selected folder not found"));
        return;
    }
    const QString name = QFileInfo(clean).fileName();
    postJson(QStringLiteral("/api/files/import"),
             {{QStringLiteral("target_dir"), m_currentPath},
              {QStringLiteral("source_paths"), QStringList{clean}}},
             QStringLiteral("Including ") + (name.isEmpty() ? clean : name) + QStringLiteral("…"),
             true);
    // Poll promptly so fast Btrfs CoW reflink imports appear immediately
    QTimer::singleShot(150, this, [this]() { refresh(); refreshFiles(); });
    QTimer::singleShot(500, this, [this]() { refresh(); refreshFiles(); });
}

QVariantList DaemonClient::listLocalPlaces() const {
    QVariantList out;
    auto addIfExists = [&out](const QString &label, const QString &path) {
        if (!path.isEmpty() && QFileInfo(path).isDir()) {
            QVariantMap m;
            m.insert(QStringLiteral("label"), label);
            m.insert(QStringLiteral("path"), path);
            out.append(m);
        }
    };
    const QString home = QDir::homePath();
    addIfExists(QStringLiteral("Home"), home);
    addIfExists(QStringLiteral("Desktop"), QStandardPaths::writableLocation(QStandardPaths::DesktopLocation));
    addIfExists(QStringLiteral("Documents"), QStandardPaths::writableLocation(QStandardPaths::DocumentsLocation));
    addIfExists(QStringLiteral("Downloads"), QStandardPaths::writableLocation(QStandardPaths::DownloadLocation));
    addIfExists(QStringLiteral("Pictures"), QStandardPaths::writableLocation(QStandardPaths::PicturesLocation));
    addIfExists(QStringLiteral("Music"), QStandardPaths::writableLocation(QStandardPaths::MusicLocation));
    addIfExists(QStringLiteral("Videos"), QStandardPaths::writableLocation(QStandardPaths::MoviesLocation));

    // Include mounted removable/NAS drives if present
    const QString user = QFileInfo(home).fileName();
    for (const QString &mountBase : {QStringLiteral("/run/media/") + user, QStringLiteral("/mnt")}) {
        QDir md(mountBase);
        if (!md.exists()) continue;
        for (const QFileInfo &fi : md.entryInfoList(QDir::Dirs | QDir::NoDotAndDotDot, QDir::Name)) {
            addIfExists(fi.fileName(), fi.absoluteFilePath());
        }
    }
    return out;
}

QVariantList DaemonClient::listLocalSubdirs(const QString &dirPath, bool showHidden) const {
    QVariantList out;
    QDir dir(dirPath.isEmpty() ? QDir::homePath() : dirPath);
    if (!dir.exists()) return out;
    QDir::Filters filters = QDir::Dirs | QDir::NoDotAndDotDot | QDir::Readable;
    if (showHidden) filters |= QDir::Hidden;
    const QFileInfoList entries = dir.entryInfoList(filters, QDir::Name | QDir::IgnoreCase);
    const QString vaultClean = m_vaultRoot;
    for (const QFileInfo &fi : entries) {
        const QString abs = fi.absoluteFilePath();
        // Skip Valise's own vault root to prevent importing vault into itself
        if (!vaultClean.isEmpty() && abs == vaultClean) continue;
        QDir child(abs);
        const bool hasSub = !child.entryList(QDir::Dirs | QDir::NoDotAndDotDot).isEmpty();
        QVariantMap m;
        m.insert(QStringLiteral("name"), fi.fileName());
        m.insert(QStringLiteral("path"), abs);
        m.insert(QStringLiteral("has_subdirs"), hasSub);
        out.append(m);
    }
    return out;
}

QString DaemonClient::parentDir(const QString &dirPath) const {
    QDir d(dirPath);
    if (!d.cdUp()) return dirPath;
    return d.absolutePath();
}

QString DaemonClient::dirBaseName(const QString &dirPath) const {
    if (dirPath == QStringLiteral("/")) return QStringLiteral("/");
    const QString name = QFileInfo(dirPath).fileName();
    return name.isEmpty() ? dirPath : name;
}

QString DaemonClient::homePath() const {
    return QDir::homePath();
}

void DaemonClient::importUrls(const QVariantList &urls) {
    QStringList paths;
    for (const auto &v : urls) {
        const QUrl u = v.toUrl().isValid() ? v.toUrl() : QUrl(v.toString());
        const QString lp = u.isLocalFile() ? u.toLocalFile() : v.toString();
        if (!lp.isEmpty()) paths.append(lp);
    }
    if (paths.isEmpty()) return;
    postJson(QStringLiteral("/api/files/import"),
             {{QStringLiteral("target_dir"), m_currentPath},
              {QStringLiteral("source_paths"), paths}},
             QStringLiteral("Added to your files"),
             true);
}

void DaemonClient::importFolderUrl(const QString &urlStr) {
    importUrls({urlStr});
}

void DaemonClient::deleteFile(const QString &relPath) {
    postJson(QStringLiteral("/api/files/delete"),
             {{QStringLiteral("rel_path"), relPath}},
             QStringLiteral("Moved to Trash"),
             true);
}

void DaemonClient::deleteFiles(const QStringList &relPaths) {
    if (relPaths.isEmpty()) return;
    if (relPaths.size() == 1) {
        deleteFile(relPaths.first());
        return;
    }
    postJson(QStringLiteral("/api/files/delete-batch"),
             {{QStringLiteral("rel_paths"), relPaths}},
             QStringLiteral("Moved ") + QString::number(relPaths.size()) + QStringLiteral(" items to Trash"),
             true);
    QTimer::singleShot(250, this, [this]() { refresh(); refreshFiles(); });
}

void DaemonClient::renameFile(const QString &relPath, const QString &newName) {
    const QString clean = newName.trimmed();
    if (clean.isEmpty()) return;
    postJson(QStringLiteral("/api/files/rename"),
             {{QStringLiteral("rel_path"), relPath},
              {QStringLiteral("new_name"), clean}},
             QStringLiteral("Renamed to ") + clean,
             true);
}

void DaemonClient::moveFile(const QString &relPath, const QString &targetDir) {
    const QString destLabel = targetDir.isEmpty() ? QStringLiteral("Vault") : targetDir.section(QLatin1Char('/'), -1);
    postJson(QStringLiteral("/api/files/move"),
             {{QStringLiteral("rel_path"), relPath},
              {QStringLiteral("target_dir"), targetDir}},
             QStringLiteral("Moved to ") + destLabel,
             true);
}

void DaemonClient::moveFiles(const QStringList &relPaths, const QString &targetDir) {
    if (relPaths.isEmpty()) return;
    if (relPaths.size() == 1) {
        moveFile(relPaths.first(), targetDir);
        return;
    }
    const QString destLabel = targetDir.isEmpty() ? QStringLiteral("Vault") : targetDir.section(QLatin1Char('/'), -1);
    postJson(QStringLiteral("/api/files/move-batch"),
             {{QStringLiteral("rel_paths"), relPaths},
              {QStringLiteral("target_dir"), targetDir}},
             QStringLiteral("Moved ") + QString::number(relPaths.size()) + QStringLiteral(" items to ") + destLabel,
             true);
    QTimer::singleShot(250, this, [this]() { refresh(); refreshFiles(); });
}

void DaemonClient::refreshAllFolders() {
    auto *reply = m_nam.get(makeRequest(QUrl(m_apiBase + QStringLiteral("/api/files/dirs"))));
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        reply->deleteLater();
        if (reply->error() != QNetworkReply::NoError) {
            if (reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() == 401) {
                loadApiToken();
            }
            return;
        }
        const auto doc = QJsonDocument::fromJson(reply->readAll());
        if (!doc.isObject()) return;
        QStringList dirs;
        for (const auto &v : doc.object().value(QStringLiteral("dirs")).toArray()) {
            dirs.append(v.toString());
        }
        if (dirs != m_allFolders) {
            m_allFolders = dirs;
            emit allFoldersChanged();
        }
    });
}

void DaemonClient::openDriveItem(const QString &relPath) {
    if (m_vaultRoot.isEmpty()) return;
    openLocalPath(QDir(m_vaultRoot).filePath(relPath));
}

void DaemonClient::openVaultFolder() {
    if (m_vaultRoot.isEmpty()) return;
    openLocalPath(m_vaultRoot);
}

QString DaemonClient::driveItemUrl(const QString &relPath) const {
    if (m_vaultRoot.isEmpty() || relPath.isEmpty()) return QString();
    return QUrl::fromLocalFile(QDir(m_vaultRoot).filePath(relPath)).toString();
}

QString DaemonClient::driveItemAbsPath(const QString &relPath) const {
    if (m_vaultRoot.isEmpty()) return QString();
    if (relPath.isEmpty()) return m_vaultRoot;
    return QDir(m_vaultRoot).filePath(relPath);
}

QVariantMap DaemonClient::readTextPreview(const QString &relPath, int maxBytes) const {
    QVariantMap out;
    out.insert(QStringLiteral("ok"), false);
    if (m_vaultRoot.isEmpty() || relPath.isEmpty()) return out;
    const QString absPath = QDir(m_vaultRoot).filePath(relPath);
    QFile f(absPath);
    if (!f.open(QIODevice::ReadOnly)) {
        out.insert(QStringLiteral("error"), QStringLiteral("Unable to read file"));
        return out;
    }
    const qint64 limit = qBound(qint64(1024), static_cast<qint64>(maxBytes), qint64(512 * 1024));
    const QByteArray raw = f.read(limit + 1);
    const bool truncated = raw.size() > limit;
    const QByteArray slice = truncated ? raw.left(limit) : raw;
    if (slice.contains('\0')) {
        out.insert(QStringLiteral("error"), QStringLiteral("Binary file"));
        return out;
    }
    out.insert(QStringLiteral("ok"), true);
    out.insert(QStringLiteral("text"), QString::fromUtf8(slice));
    out.insert(QStringLiteral("truncated"), truncated);
    return out;
}

void DaemonClient::clearPdfPreview() {
    m_pdfActiveRel.clear();
    if (!m_pdfTempDir.isEmpty()) {
        QDir(m_pdfTempDir).removeRecursively();
        m_pdfTempDir.clear();
    }
}

void DaemonClient::requestPdfPreview(const QString &relPath, int maxPages) {
    clearPdfPreview();
    if (m_vaultRoot.isEmpty() || relPath.isEmpty()) return;
    const QString absPath = QDir(m_vaultRoot).filePath(relPath);
    if (!QFileInfo::exists(absPath)) {
        emit pdfPreviewReady(relPath, {}, QStringLiteral("File not found"));
        return;
    }
    const QString tmpBase = QStandardPaths::writableLocation(QStandardPaths::TempLocation);
    const QString dirPath = QDir(tmpBase).filePath(
        QStringLiteral("valise-pdf-") + QUuid::createUuid().toString(QUuid::Id128));
    if (!QDir().mkpath(dirPath)) {
        emit pdfPreviewReady(relPath, {}, QStringLiteral("Could not create preview cache"));
        return;
    }
    m_pdfTempDir = dirPath;
    m_pdfActiveRel = relPath;

    auto *proc = new QProcess(this);
    const QString prefix = QDir(dirPath).filePath(QStringLiteral("page"));
    const int capped = qBound(1, maxPages, 12);
    connect(proc, QOverload<int, QProcess::ExitStatus>::of(&QProcess::finished), this,
            [this, proc, relPath, dirPath](int exitCode, QProcess::ExitStatus exitStatus) {
                proc->deleteLater();
                if (m_pdfActiveRel != relPath || m_pdfTempDir != dirPath) {
                    QDir(dirPath).removeRecursively();
                    return;
                }
                if (exitStatus != QProcess::NormalExit || exitCode != 0) {
                    emit pdfPreviewReady(relPath, {}, QStringLiteral("PDF preview unavailable — press Enter to open"));
                    return;
                }
                QDir d(dirPath);
                const QStringList files = d.entryList({QStringLiteral("page-*.png")}, QDir::Files, QDir::Name);
                QStringList urls;
                urls.reserve(files.size());
                for (const QString &fn : files) {
                    urls.append(QUrl::fromLocalFile(d.filePath(fn)).toString());
                }
                emit pdfPreviewReady(relPath, urls, urls.isEmpty() ? QStringLiteral("No pages rendered") : QString());
            });
    connect(proc, &QProcess::errorOccurred, this, [this, proc, relPath, dirPath](QProcess::ProcessError) {
        proc->deleteLater();
        if (m_pdfActiveRel == relPath && m_pdfTempDir == dirPath) {
            emit pdfPreviewReady(relPath, {}, QStringLiteral("Install poppler (pdftoppm) for inline PDF preview"));
        }
    });
    proc->start(QStringLiteral("pdftoppm"),
                {QStringLiteral("-png"), QStringLiteral("-r"), QStringLiteral("136"),
                 QStringLiteral("-f"), QStringLiteral("1"), QStringLiteral("-l"), QString::number(capped),
                 absPath, prefix});
}

void DaemonClient::openLocalPath(const QString &path) {
    // Launch directly via GIO (honors MIME inheritance and user's default app without portal chooser prompts)
    if (QProcess::startDetached(QStringLiteral("gio"), {QStringLiteral("open"), path})) {
        return;
    }
    QDesktopServices::openUrl(QUrl::fromLocalFile(path));
}

void DaemonClient::setDiscoverable(bool enabled) {
    m_discoverable = enabled;
    if (enabled) {
        m_discoverableExpiresIn = 180;
        m_discoverableDeadlineMs = QDateTime::currentMSecsSinceEpoch() + 180000;
        m_countdownTimer.start();
    } else {
        m_discoverableExpiresIn = 0;
        m_discoverableDeadlineMs = 0;
        m_countdownTimer.stop();
    }
    emit discoverableChanged();
    postJson(QStringLiteral("/api/discoverable"),
             {{QStringLiteral("enabled"), enabled}},
             enabled ? QStringLiteral("Discoverable on Wi-Fi for 3 minutes")
                     : QStringLiteral("Hidden on Wi-Fi (Stealth)"));
}

void DaemonClient::postJson(const QString &endpoint, const QVariantMap &payload, const QString &successHint, bool reloadFiles) {
    QNetworkRequest req = makeRequest(QUrl(m_apiBase + endpoint));
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    const QByteArray body = QJsonDocument::fromVariant(payload).toJson(QJsonDocument::Compact);

    auto *reply = m_nam.post(req, body);
    connect(reply, &QNetworkReply::finished, this, [this, reply, successHint, reloadFiles]() {
        reply->deleteLater();
        if (reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() == 401) {
            loadApiToken();
        }
        const auto doc = QJsonDocument::fromJson(reply->readAll());
        if (doc.isObject() && doc.object().contains(QStringLiteral("error"))) {
            setToast(doc.object().value(QStringLiteral("error")).toString());
        } else if (reply->error() != QNetworkReply::NoError) {
            setToast(QStringLiteral("Unable to reach local sync service"));
        } else if (!successHint.isEmpty()) {
            setToast(successHint);
        }
        refresh();
        if (reloadFiles) refreshFiles();
    });
}

void DaemonClient::syncNow() {
    postJson(QStringLiteral("/api/sync"), {}, QStringLiteral("Sync complete"), true);
}

void DaemonClient::cancelTransfer() {
    m_progress.insert(QStringLiteral("active"), false);
    m_progress.insert(QStringLiteral("phase"), QStringLiteral("idle"));
    emit stateChanged();
    postJson(QStringLiteral("/api/transfer/cancel"), {}, QStringLiteral("Transfer cancelled"), true);
    QTimer::singleShot(250, this, [this]() { refresh(); refreshFiles(); });
}

void DaemonClient::syncAddr(const QString &addr) {
    postJson(QStringLiteral("/api/sync"), {{QStringLiteral("addr"), addr}}, QStringLiteral("Synced"), true);
}

void DaemonClient::pairAddr(const QString &addr) {
    postJson(QStringLiteral("/api/peers/pair"),
             {{QStringLiteral("addr"), addr.trimmed()}},
             QStringLiteral("Pairing request sent — confirm on the other device"),
             true);
}

void DaemonClient::approvePair(const QString &deviceId) {
    postJson(QStringLiteral("/api/peers/approve"),
             {{QStringLiteral("device_id"), deviceId}},
             QStringLiteral("Device paired and syncing"),
             true);
}

void DaemonClient::rejectPair(const QString &deviceId) {
    postJson(QStringLiteral("/api/peers/reject"), {{QStringLiteral("device_id"), deviceId}});
}

void DaemonClient::removePeer(const QString &deviceId) {
    postJson(QStringLiteral("/api/peers/remove"),
             {{QStringLiteral("device_id"), deviceId}},
             QStringLiteral("Device removed"));
}

void DaemonClient::resolveConflict(const QString &folderId, const QString &conflictRelPath, const QString &strategy) {
    postJson(QStringLiteral("/api/conflicts/resolve"),
             {{QStringLiteral("folder_id"), folderId},
              {QStringLiteral("conflict_rel_path"), conflictRelPath},
              {QStringLiteral("strategy"), strategy}},
             QStringLiteral("Conflict resolved"),
             true);
}

void DaemonClient::restoreTrash(const QString &folderId, const QString &trashId) {
    postJson(QStringLiteral("/api/trash/restore"),
             {{QStringLiteral("folder_id"), folderId}, {QStringLiteral("trash_id"), trashId}},
             QStringLiteral("Restored to Files"),
             true);
}

void DaemonClient::emptyTrash(const QString &folderId) {
    postJson(QStringLiteral("/api/trash/empty"),
             {{QStringLiteral("folder_id"), folderId}},
             QStringLiteral("Trash emptied"),
             true);
}

void DaemonClient::startWifiDirect() {
    postJson(QStringLiteral("/api/wifi-direct/start"), {}, QStringLiteral("Direct Connect enabled"));
}

void DaemonClient::stopWifiDirect() {
    postJson(QStringLiteral("/api/wifi-direct/stop"), {}, QStringLiteral("Direct Connect turned off"));
}

void DaemonClient::copyText(const QString &text) {
    if (auto *cb = QGuiApplication::clipboard()) {
        cb->setText(text);
        setToast(QStringLiteral("Copied"));
    }
}

QString DaemonClient::formatBytes(double bytes) const {
    if (bytes <= 0.0) return QStringLiteral("—");
    if (bytes < 1024.0) return QString::number(static_cast<qint64>(bytes)) + QStringLiteral(" B");
    if (bytes < 1024.0 * 1024.0) return QString::number(bytes / 1024.0, 'f', 1) + QStringLiteral(" KB");
    if (bytes < 1024.0 * 1024.0 * 1024.0) return QString::number(bytes / (1024.0 * 1024.0), 'f', 1) + QStringLiteral(" MB");
    return QString::number(bytes / (1024.0 * 1024.0 * 1024.0), 'f', 2) + QStringLiteral(" GB");
}

QString DaemonClient::formatDate(double mtimeMs) const {
    if (mtimeMs <= 0.0) return QStringLiteral("—");
    const auto dt = QDateTime::fromMSecsSinceEpoch(static_cast<qint64>(mtimeMs));
    const auto today = QDate::currentDate();
    if (dt.date() == today) return QStringLiteral("Today, ") + dt.toString(QStringLiteral("HH:mm"));
    if (dt.date() == today.addDays(-1)) return QStringLiteral("Yesterday");
    if (dt.date().year() == today.year()) return dt.toString(QStringLiteral("MMM d"));
    return dt.toString(QStringLiteral("MMM d, yyyy"));
}
