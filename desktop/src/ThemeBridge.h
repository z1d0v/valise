#pragma once

#include <QColor>
#include <QFileSystemWatcher>
#include <QObject>
#include <QString>

class ThemeBridge : public QObject {
    Q_OBJECT
    Q_PROPERTY(QString themeMode READ themeMode WRITE setThemeMode NOTIFY themeChanged)
    Q_PROPERTY(bool isDark READ isDark NOTIFY themeChanged)
    Q_PROPERTY(int radius READ radius NOTIFY themeChanged)
    Q_PROPERTY(QColor background READ background NOTIFY themeChanged)
    Q_PROPERTY(QColor surface READ surface NOTIFY themeChanged)
    Q_PROPERTY(QColor surfaceAlt READ surfaceAlt NOTIFY themeChanged)
    Q_PROPERTY(QColor border READ border NOTIFY themeChanged)
    Q_PROPERTY(QColor foreground READ foreground NOTIFY themeChanged)
    Q_PROPERTY(QColor muted READ muted NOTIFY themeChanged)
    Q_PROPERTY(QColor accent READ accent NOTIFY themeChanged)
    Q_PROPERTY(QColor onAccent READ onAccent NOTIFY themeChanged)
    Q_PROPERTY(QColor success READ success NOTIFY themeChanged)
    Q_PROPERTY(QColor warning READ warning NOTIFY themeChanged)
    Q_PROPERTY(QColor danger READ danger NOTIFY themeChanged)

public:
    explicit ThemeBridge(QObject *parent = nullptr);

    QString themeMode() const { return m_themeMode; }
    Q_INVOKABLE void setThemeMode(const QString &mode);

    bool isDark() const { return m_background.lightness() < 128; }
    int radius() const { return m_radius; }
    QColor background() const { return m_background; }
    QColor surface() const { return m_surface; }
    QColor surfaceAlt() const { return m_surfaceAlt; }
    QColor border() const { return m_border; }
    QColor foreground() const { return m_foreground; }
    QColor muted() const { return m_muted; }
    QColor accent() const { return m_accent; }
    QColor onAccent() const { return m_onAccent; }
    QColor success() const { return m_success; }
    QColor warning() const { return m_warning; }
    QColor danger() const { return m_danger; }

signals:
    void themeChanged();

private slots:
    void reload();

private:
    void applyDarkPalette();
    void applyLightPalette();

    QString m_themeMode{QStringLiteral("system")};
    QString m_themePath;
    int m_radius = 6;
    QFileSystemWatcher m_watcher;

    QColor m_background{QStringLiteral("#000000")};
    QColor m_surface{QStringLiteral("#0C0C10")};
    QColor m_surfaceAlt{QStringLiteral("#141419")};
    QColor m_border{QStringLiteral("#26262E")};
    QColor m_foreground{QStringLiteral("#F4F1EA")};
    QColor m_muted{QStringLiteral("#8C887F")};
    QColor m_accent{QStringLiteral("#C5A164")};
    QColor m_onAccent{QStringLiteral("#000000")};
    QColor m_success{QStringLiteral("#69B883")};
    QColor m_warning{QStringLiteral("#DFC28C")};
    QColor m_danger{QStringLiteral("#D9534F")};
};
