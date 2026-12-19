#pragma once

#include <QObject>
#include <QString>
#include <QStringList>
#include <QVariantMap>
#include <functional>

class PortalFilePicker : public QObject {
    Q_OBJECT
public:
    explicit PortalFilePicker(QObject *parent = nullptr);

    void openFiles(const QString &title,
                   const QString &startDir,
                   bool multiple,
                   std::function<void(const QStringList &)> onSelected);

    void openFolders(const QString &title,
                     const QString &startDir,
                     bool multiple,
                     std::function<void(const QStringList &)> onSelected);

private slots:
    void onPortalResponse(uint response, const QVariantMap &results);

private:
    void openViaPortal(const QString &title,
                       const QString &startDir,
                       bool directoryMode,
                       bool multiple,
                       std::function<void(const QStringList &)> onSelected);
    void disconnectPending();

    QString m_activeRequestPath;
    std::function<void(const QStringList &)> m_callback;
    static quint64 s_tokenCounter;
};
