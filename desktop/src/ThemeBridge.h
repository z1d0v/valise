#pragma once

#include <QColor>
#include <QFileSystemWatcher>
#include <QObject>
#include <QString>

class ThemeBridge : public QObject {
    Q_OBJECT
    Q_PROPERTY(QColor background READ background NOTIFY themeChanged)
    Q_PROPERTY(QColor surface READ surface NOTIFY themeChanged)
    Q_PROPERTY(QColor surfaceAlt READ surfaceAlt NOTIFY themeChanged)
    Q_PROPERTY(QColor border READ border NOTIFY themeChanged)
    Q_PROPERTY(QColor foreground READ foreground NOTIFY themeChanged)
    Q_PROPERTY(QColor muted READ muted NOTIFY themeChanged)
    Q_PROPERTY(QColor accent READ accent NOTIFY themeChanged)
    Q_PROPERTY(QColor success READ success NOTIFY themeChanged)
    Q_PROPERTY(QColor warning READ warning NOTIFY themeChanged)
    Q_PROPERTY(QColor danger READ danger NOTIFY themeChanged)

public:
    explicit ThemeBridge(QObject *parent = nullptr);

    QColor background() const { return m_background; }
    QColor surface() const { return m_surface; }
    QColor surfaceAlt() const { return m_surfaceAlt; }
    QColor border() const { return m_border; }
    QColor foreground() const { return m_foreground; }
    QColor muted() const { return m_muted; }
    QColor accent() const { return m_accent; }
    QColor success() const { return m_success; }
    QColor warning() const { return m_warning; }
    QColor danger() const { return m_danger; }

signals:
    void themeChanged();

private slots:
    void reload();

private:
    QString m_themePath;
    QFileSystemWatcher m_watcher;

    QColor m_background{QStringLiteral("#08080A")};
    QColor m_surface{QStringLiteral("#111318")};
    QColor m_surfaceAlt{QStringLiteral("#181B22")};
    QColor m_border{QStringLiteral("#232630")};
    QColor m_foreground{QStringLiteral("#EEF1F6")};
    QColor m_muted{QStringLiteral("#868C9B")};
    QColor m_accent{QStringLiteral("#C5A164")};
    QColor m_success{QStringLiteral("#46C985")};
    QColor m_warning{QStringLiteral("#DFC28C")};
    QColor m_danger{QStringLiteral("#E06666")};
};
