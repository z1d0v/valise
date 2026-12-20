#pragma once

#include <QNetworkAccessManager>
#include <QNetworkRequest>
#include <QObject>
#include <QTimer>
#include <QVariantList>
#include <QVariantMap>

#include "PortalFilePicker.h"

class DaemonClient : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool connected READ connected NOTIFY stateChanged)
    Q_PROPERTY(QString deviceId READ deviceId NOTIFY stateChanged)
    Q_PROPERTY(QString formattedId READ formattedId NOTIFY stateChanged)
    Q_PROPERTY(QString deviceName READ deviceName NOTIFY stateChanged)
    Q_PROPERTY(QString vaultRoot READ vaultRoot NOTIFY stateChanged)
    Q_PROPERTY(QString vaultKeyFingerprint READ vaultKeyFingerprint NOTIFY stateChanged)
    Q_PROPERTY(bool blindAnchor READ blindAnchor NOTIFY stateChanged)
    Q_PROPERTY(int syncPort READ syncPort NOTIFY stateChanged)
    Q_PROPERTY(bool discoverable READ discoverable NOTIFY discoverableChanged)
    Q_PROPERTY(int discoverableExpiresIn READ discoverableExpiresIn NOTIFY discoverableChanged)
    Q_PROPERTY(QStringList localIps READ localIps NOTIFY stateChanged)
    Q_PROPERTY(QVariantMap progress READ progress NOTIFY stateChanged)
    Q_PROPERTY(QVariantMap syncHealth READ syncHealth NOTIFY syncHealthChanged)
    Q_PROPERTY(QStringList pendingPaths READ pendingPaths NOTIFY syncHealthChanged)
    Q_PROPERTY(QVariantList folders READ folders NOTIFY foldersChanged)
    Q_PROPERTY(QVariantList trustedPeers READ trustedPeers NOTIFY trustedPeersChanged)
    Q_PROPERTY(QVariantList discoveredPeers READ discoveredPeers NOTIFY discoveredPeersChanged)
    Q_PROPERTY(QVariantList pendingPairs READ pendingPairs NOTIFY pendingPairsChanged)
    Q_PROPERTY(QVariantList conflicts READ conflicts NOTIFY conflictsChanged)
    Q_PROPERTY(QVariantList trash READ trash NOTIFY trashChanged)
    Q_PROPERTY(QVariantMap wifiDirect READ wifiDirect NOTIFY stateChanged)
    Q_PROPERTY(QVariantList events READ events NOTIFY eventsChanged)

    // Unified Drive File Browser state
    Q_PROPERTY(QString currentPath READ currentPath NOTIFY filesChanged)
    Q_PROPERTY(QString searchQuery READ searchQuery WRITE setSearchQuery NOTIFY filesChanged)
    Q_PROPERTY(QVariantList fileEntries READ fileEntries NOTIFY filesChanged)
    Q_PROPERTY(QStringList allFolders READ allFolders NOTIFY allFoldersChanged)
    Q_PROPERTY(bool canGoBack READ canGoBack NOTIFY filesChanged)
    Q_PROPERTY(bool canGoForward READ canGoForward NOTIFY filesChanged)
    Q_PROPERTY(QString toastMessage READ toastMessage NOTIFY toastChanged)
    Q_PROPERTY(QString appVersion READ appVersion CONSTANT)

public:
    explicit DaemonClient(const QString &apiBase, QObject *parent = nullptr);
    ~DaemonClient() override;

    bool connected() const { return m_connected; }
    QString deviceId() const { return m_deviceId; }
    QString formattedId() const { return m_formattedId; }
    QString deviceName() const { return m_deviceName; }
    QString vaultRoot() const { return m_vaultRoot; }
    QString vaultKeyFingerprint() const { return m_vaultKeyFingerprint; }
    bool blindAnchor() const { return m_blindAnchor; }
    int syncPort() const { return m_syncPort; }
    bool discoverable() const { return m_discoverable; }
    int discoverableExpiresIn() const { return m_discoverableExpiresIn; }
    QStringList localIps() const { return m_localIps; }
    QVariantMap progress() const { return m_progress; }
    QVariantMap syncHealth() const { return m_syncHealth; }
    QStringList pendingPaths() const { return m_pendingPaths; }
    QVariantList folders() const { return m_folders; }
    QVariantList trustedPeers() const { return m_trustedPeers; }
    QVariantList discoveredPeers() const { return m_discoveredPeers; }
    QVariantList pendingPairs() const { return m_pendingPairs; }
    QVariantList conflicts() const { return m_conflicts; }
    QVariantList trash() const { return m_trash; }
    QVariantMap wifiDirect() const { return m_wifiDirect; }
    QVariantList events() const { return m_events; }

    QString currentPath() const { return m_currentPath; }
    QString searchQuery() const { return m_searchQuery; }
    QVariantList fileEntries() const { return m_fileEntries; }
    QStringList allFolders() const { return m_allFolders; }
    bool canGoBack() const { return m_historyIdx > 0; }
    bool canGoForward() const { return m_historyIdx >= 0 && m_historyIdx + 1 < m_history.size(); }
    QString toastMessage() const { return m_toastMessage; }
    QString appVersion() const {
#ifdef VALISE_VERSION
        return QStringLiteral(VALISE_VERSION);
#else
        return QStringLiteral("0.10.0");
#endif
    }

    Q_INVOKABLE void refresh();
    Q_INVOKABLE void refreshFiles();
    Q_INVOKABLE void browsePath(const QString &relPath);
    Q_INVOKABLE void navigateUp();
    Q_INVOKABLE void goBack();
    Q_INVOKABLE void goForward();
    Q_INVOKABLE void setSearchQuery(const QString &q);
    Q_INVOKABLE void createFolder(const QString &name);
    Q_INVOKABLE void pickAndImportFiles();
    Q_INVOKABLE void pickAndImportFolder();
    Q_INVOKABLE void importFolderPath(const QString &dirPath);
    Q_INVOKABLE QVariantList listLocalPlaces() const;
    Q_INVOKABLE QVariantList listLocalSubdirs(const QString &dirPath, bool showHidden = false) const;
    Q_INVOKABLE QString parentDir(const QString &dirPath) const;
    Q_INVOKABLE QString dirBaseName(const QString &dirPath) const;
    Q_INVOKABLE QString homePath() const;
    Q_INVOKABLE void importUrls(const QVariantList &urls);
    Q_INVOKABLE void importFolderUrl(const QString &urlStr);
    Q_INVOKABLE void deleteFile(const QString &relPath);
    Q_INVOKABLE void deleteFiles(const QStringList &relPaths);
    Q_INVOKABLE void renameFile(const QString &relPath, const QString &newName);
    Q_INVOKABLE void moveFile(const QString &relPath, const QString &targetDir);
    Q_INVOKABLE void moveFiles(const QStringList &relPaths, const QString &targetDir);
    Q_INVOKABLE void refreshAllFolders();
    Q_INVOKABLE void openDriveItem(const QString &relPath);
    Q_INVOKABLE void openVaultFolder();
    Q_INVOKABLE QString driveItemUrl(const QString &relPath) const;
    Q_INVOKABLE QString driveItemAbsPath(const QString &relPath) const;
    Q_INVOKABLE QVariantMap readTextPreview(const QString &relPath, int maxBytes = 131072) const;
    Q_INVOKABLE void requestPdfPreview(const QString &relPath, int maxPages = 8);
    Q_INVOKABLE void clearPdfPreview();
    Q_INVOKABLE void openLocalPath(const QString &path);
    Q_INVOKABLE void setDiscoverable(bool enabled);

    Q_INVOKABLE void startLocalDaemon();
    Q_INVOKABLE void syncNow();
    Q_INVOKABLE void cancelTransfer();
    Q_INVOKABLE void syncAddr(const QString &addr);
    Q_INVOKABLE void pairAddr(const QString &addr);
    Q_INVOKABLE void approvePair(const QString &deviceId);
    Q_INVOKABLE void rejectPair(const QString &deviceId);
    Q_INVOKABLE void removePeer(const QString &deviceId);
    Q_INVOKABLE void resolveConflict(const QString &folderId, const QString &conflictRelPath, const QString &strategy);
    Q_INVOKABLE void restoreTrash(const QString &folderId, const QString &trashId);
    Q_INVOKABLE void emptyTrash(const QString &folderId);
    Q_INVOKABLE void startWifiDirect();
    Q_INVOKABLE void stopWifiDirect();
    Q_INVOKABLE void copyText(const QString &text);
    Q_INVOKABLE QString formatBytes(double bytes) const;
    Q_INVOKABLE QString formatDate(double mtimeMs) const;

signals:
    void stateChanged();
    void discoverableChanged();
    void syncHealthChanged();
    void foldersChanged();
    void trustedPeersChanged();
    void discoveredPeersChanged();
    void pendingPairsChanged();
    void conflictsChanged();
    void trashChanged();
    void eventsChanged();
    void filesChanged();
    void allFoldersChanged();
    void toastChanged();
    void pdfPreviewReady(const QString &relPath, const QStringList &pageUrls, const QString &error);

private:
    QNetworkRequest makeRequest(const QUrl &url);
    void loadApiToken();
    void postJson(const QString &endpoint, const QVariantMap &payload, const QString &successHint = QString(), bool reloadFiles = false);
    void setToast(const QString &msg);

    QString m_apiBase;
    QString m_apiToken;
    QNetworkAccessManager m_nam;
    PortalFilePicker m_picker{this};
    QTimer m_pollTimer;
    QTimer m_countdownTimer;
    QTimer m_toastTimer;
    bool m_triedAutoStart = false;
    int m_failedPolls = 0;
    qint64 m_discoverableDeadlineMs = 0;
    int m_pollCount = 0;

    bool m_connected = false;
    QString m_deviceId;
    QString m_formattedId;
    QString m_deviceName{QStringLiteral("This Computer")};
    QString m_vaultRoot;
    QString m_vaultKeyFingerprint;
    bool m_blindAnchor = false;
    int m_syncPort = 47747;
    bool m_discoverable = false;
    int m_discoverableExpiresIn = 0;
    QStringList m_localIps;
    QVariantMap m_progress;
    QVariantMap m_syncHealth;
    QStringList m_pendingPaths;
    QVariantList m_folders;
    QVariantList m_trustedPeers;
    QVariantList m_discoveredPeers;
    QVariantList m_pendingPairs;
    QVariantList m_conflicts;
    QVariantList m_trash;
    QVariantMap m_wifiDirect;
    QVariantList m_events;

    QString m_currentPath;
    QString m_searchQuery;
    QVariantList m_fileEntries;
    QStringList m_allFolders;
    QStringList m_history{QString()};
    int m_historyIdx = 0;
    QString m_pdfTempDir;
    QString m_pdfActiveRel;
    QString m_toastMessage;
};
