#include "PortalFilePicker.h"

#include <QCoreApplication>
#include <QDBusConnection>
#include <QDBusInterface>
#include <QDBusMessage>
#include <QDBusObjectPath>
#include <QDBusPendingCallWatcher>
#include <QDBusPendingReply>
#include <QDir>
#include <QFile>
#include <QFileDialog>
#include <QUrl>

quint64 PortalFilePicker::s_tokenCounter = 0;

namespace {
QString normalizeLocalPath(const QString &raw) {
    QString p = raw.trimmed();
    if (p.startsWith(QStringLiteral("file://"))) {
        p = QUrl(p).toLocalFile();
    }
    while (p.size() > 1 && p.endsWith(QLatin1Char('/'))) {
        p.chop(1);
    }
    return p;
}
} // namespace

PortalFilePicker::PortalFilePicker(QObject *parent)
    : QObject(parent) {}

void PortalFilePicker::openFiles(const QString &title,
                                 const QString &startDir,
                                 bool multiple,
                                 std::function<void(const QStringList &)> onSelected) {
    openViaPortal(title, startDir, false, multiple, std::move(onSelected));
}

void PortalFilePicker::openFolders(const QString &title,
                                   const QString &startDir,
                                   bool multiple,
                                   std::function<void(const QStringList &)> onSelected) {
    openViaPortal(title, startDir, true, multiple, std::move(onSelected));
}

void PortalFilePicker::disconnectPending() {
    if (!m_activeRequestPath.isEmpty()) {
        QDBusConnection::sessionBus().disconnect(
            QStringLiteral("org.freedesktop.portal.Desktop"),
            m_activeRequestPath,
            QStringLiteral("org.freedesktop.portal.Request"),
            QStringLiteral("Response"),
            this,
            SLOT(onPortalResponse(uint,QVariantMap)));
        m_activeRequestPath.clear();
    }
}

void PortalFilePicker::openViaPortal(const QString &title,
                                     const QString &startDir,
                                     bool directoryMode,
                                     bool multiple,
                                     std::function<void(const QStringList &)> onSelected) {
    disconnectPending();
    m_callback = std::move(onSelected);

    QDBusConnection bus = QDBusConnection::sessionBus();
    if (!bus.isConnected()) {
        // Fallback only when no session D-Bus is available
        QStringList chosen;
        if (directoryMode) {
            QFileDialog dlg(nullptr, title, startDir);
            dlg.setFileMode(QFileDialog::Directory);
            dlg.setOption(QFileDialog::ShowDirsOnly, true);
            if (dlg.exec() == QDialog::Accepted) {
                for (const QString &f : dlg.selectedFiles()) {
                    const QString clean = normalizeLocalPath(f);
                    if (!clean.isEmpty()) chosen.append(clean);
                }
            }
        } else {
            chosen = QFileDialog::getOpenFileNames(nullptr, title, startDir);
        }
        auto cb = std::move(m_callback);
        m_callback = nullptr;
        if (cb && !chosen.isEmpty()) cb(chosen);
        return;
    }

    const QString token = QStringLiteral("valise_%1_%2")
                              .arg(QCoreApplication::applicationPid())
                              .arg(++s_tokenCounter);
    QString sender = bus.baseService();
    if (sender.startsWith(QLatin1Char(':'))) sender.remove(0, 1);
    sender.replace(QLatin1Char('.'), QLatin1Char('_'));

    const QString expectedPath =
        QStringLiteral("/org/freedesktop/portal/desktop/request/%1/%2").arg(sender, token);
    m_activeRequestPath = expectedPath;

    // Subscribe BEFORE issuing OpenFile so fast responses are never missed
    bus.connect(
        QStringLiteral("org.freedesktop.portal.Desktop"),
        m_activeRequestPath,
        QStringLiteral("org.freedesktop.portal.Request"),
        QStringLiteral("Response"),
        this,
        SLOT(onPortalResponse(uint,QVariantMap)));

    QVariantMap options;
    options.insert(QStringLiteral("handle_token"), token);
    options.insert(QStringLiteral("directory"), directoryMode);
    options.insert(QStringLiteral("multiple"), multiple);
    options.insert(QStringLiteral("modal"), true);
    options.insert(QStringLiteral("accept_label"),
                   directoryMode ? QStringLiteral("Include Folder") : QStringLiteral("Include"));
    if (!startDir.isEmpty()) {
        QByteArray folderBytes = QFile::encodeName(startDir);
        if (!folderBytes.endsWith('\0')) folderBytes.append('\0');
        options.insert(QStringLiteral("current_folder"), folderBytes);
    }

    QDBusMessage call = QDBusMessage::createMethodCall(
        QStringLiteral("org.freedesktop.portal.Desktop"),
        QStringLiteral("/org/freedesktop/portal/desktop"),
        QStringLiteral("org.freedesktop.portal.FileChooser"),
        QStringLiteral("OpenFile"));
    call << QString() << title << options;

    auto *watcher = new QDBusPendingCallWatcher(bus.asyncCall(call), this);
    connect(watcher, &QDBusPendingCallWatcher::finished, this,
            [this, watcher, title, startDir, directoryMode]() {
                QDBusPendingReply<QDBusObjectPath> reply = *watcher;
                watcher->deleteLater();
                if (reply.isError()) {
                    disconnectPending();
                    auto cb = std::move(m_callback);
                    m_callback = nullptr;
                    // Graceful fallback if portal service is unavailable
                    QStringList chosen;
                    if (directoryMode) {
                        QFileDialog dlg(nullptr, title, startDir);
                        dlg.setFileMode(QFileDialog::Directory);
                        dlg.setOption(QFileDialog::ShowDirsOnly, true);
                        if (dlg.exec() == QDialog::Accepted) {
                            for (const QString &f : dlg.selectedFiles()) {
                                const QString clean = normalizeLocalPath(f);
                                if (!clean.isEmpty()) chosen.append(clean);
                            }
                        }
                    } else {
                        chosen = QFileDialog::getOpenFileNames(nullptr, title, startDir);
                    }
                    if (cb && !chosen.isEmpty()) cb(chosen);
                    return;
                }
                const QString actualPath = reply.value().path();
                if (!actualPath.isEmpty() && actualPath != m_activeRequestPath) {
                    disconnectPending();
                    m_activeRequestPath = actualPath;
                    QDBusConnection::sessionBus().connect(
                        QStringLiteral("org.freedesktop.portal.Desktop"),
                        m_activeRequestPath,
                        QStringLiteral("org.freedesktop.portal.Request"),
                        QStringLiteral("Response"),
                        this,
                        SLOT(onPortalResponse(uint,QVariantMap)));
                }
            });
}

void PortalFilePicker::onPortalResponse(uint response, const QVariantMap &results) {
    disconnectPending();
    auto cb = std::move(m_callback);
    m_callback = nullptr;
    if (response != 0 || !cb) return;

    QStringList paths;
    const QStringList uris = results.value(QStringLiteral("uris")).toStringList();
    for (const QString &u : uris) {
        const QString clean = normalizeLocalPath(u);
        if (!clean.isEmpty()) paths.append(clean);
    }
    if (!paths.isEmpty()) {
        cb(paths);
    }
}
