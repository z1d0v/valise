#include "ThemeBridge.h"

#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonDocument>
#include <QJsonObject>
#include <QProcess>
#include <QRegularExpression>
#include <QSettings>
#include <QTextStream>

static int queryHyprlandRounding() {
    if (qEnvironmentVariableIsEmpty("HYPRLAND_INSTANCE_SIGNATURE")) {
        return 6;
    }
    QProcess proc;
    proc.start(QStringLiteral("hyprctl"), {QStringLiteral("getoption"), QStringLiteral("decoration:rounding"), QStringLiteral("-j")});
    if (!proc.waitForFinished(350) || proc.exitCode() != 0) {
        return 6;
    }
    const auto doc = QJsonDocument::fromJson(proc.readAllStandardOutput());
    if (doc.isObject() && doc.object().contains(QStringLiteral("int"))) {
        return qBound(0, doc.object().value(QStringLiteral("int")).toInt(6), 16);
    }
    return 6;
}

static QColor adjustLightness(const QColor &base, int delta) {
    QColor c = base.toHsl();
    int l = qBound(0, c.lightness() + delta, 255);
    c.setHsl(c.hue(), c.saturation(), l, c.alpha());
    return c.toRgb();
}

ThemeBridge::ThemeBridge(QObject *parent) : QObject(parent) {
    QSettings settings(QStringLiteral("valise"), QStringLiteral("valise-desktop"));
    const QString saved = settings.value(QStringLiteral("themeMode"), QStringLiteral("system")).toString();
    if (saved == QStringLiteral("dark") || saved == QStringLiteral("light") || saved == QStringLiteral("system")) {
        m_themeMode = saved;
    }

    const QString stateTheme = QDir::homePath() + QStringLiteral("/.local/state/omarchy/current/theme/colors.toml");
    const QString configTheme = QDir::homePath() + QStringLiteral("/.config/omarchy/current/theme/colors.toml");
    m_themePath = QFileInfo::exists(stateTheme) ? stateTheme : configTheme;
    m_radius = queryHyprlandRounding();
    connect(&m_watcher, &QFileSystemWatcher::fileChanged, this, &ThemeBridge::reload);
    connect(&m_watcher, &QFileSystemWatcher::directoryChanged, this, &ThemeBridge::reload);

    for (const QString &dir : {
             QDir::homePath() + QStringLiteral("/.local/state/omarchy/current/theme"),
             QDir::homePath() + QStringLiteral("/.config/omarchy/current/theme")}) {
        if (QDir(dir).exists()) {
            m_watcher.addPath(dir);
        }
    }
    reload();
}

void ThemeBridge::setThemeMode(const QString &mode) {
    const QString norm = (mode == QStringLiteral("dark") || mode == QStringLiteral("light"))
                             ? mode
                             : QStringLiteral("system");
    if (m_themeMode == norm) return;
    m_themeMode = norm;
    QSettings settings(QStringLiteral("valise"), QStringLiteral("valise-desktop"));
    settings.setValue(QStringLiteral("themeMode"), m_themeMode);
    reload();
}

void ThemeBridge::applyDarkPalette() {
    m_background = QColor(QStringLiteral("#000000"));
    m_surface = QColor(QStringLiteral("#0C0C10"));
    m_surfaceAlt = QColor(QStringLiteral("#141419"));
    m_border = QColor(QStringLiteral("#24242C"));
    m_foreground = QColor(QStringLiteral("#F4F1EA"));
    m_muted = QColor(QStringLiteral("#8C887F"));
    m_accent = QColor(QStringLiteral("#C5A164"));
    m_onAccent = QColor(QStringLiteral("#000000"));
    m_success = QColor(QStringLiteral("#69B883"));
    m_warning = QColor(QStringLiteral("#DFC28C"));
    m_danger = QColor(QStringLiteral("#D9534F"));
}

void ThemeBridge::applyLightPalette() {
    m_background = QColor(QStringLiteral("#F4EFE6"));
    m_surface = QColor(QStringLiteral("#F9F6F0"));
    m_surfaceAlt = QColor(QStringLiteral("#EBE4D7"));
    m_border = QColor(QStringLiteral("#DCD2C2"));
    m_foreground = QColor(QStringLiteral("#24211E"));
    m_muted = QColor(QStringLiteral("#6E675E"));
    m_accent = QColor(QStringLiteral("#9C7638"));
    m_onAccent = QColor(QStringLiteral("#F9F6F0"));
    m_success = QColor(QStringLiteral("#2F7A4D"));
    m_warning = QColor(QStringLiteral("#846026"));
    m_danger = QColor(QStringLiteral("#B3302A"));
}

void ThemeBridge::reload() {
    if (m_themeMode == QStringLiteral("dark")) {
        applyDarkPalette();
        emit themeChanged();
        return;
    }
    if (m_themeMode == QStringLiteral("light")) {
        applyLightPalette();
        emit themeChanged();
        return;
    }

    // System mode: start with OLED Dark fallback, then overlay active Omarchy colors.toml
    applyDarkPalette();
    if (QFileInfo::exists(m_themePath)) {
        if (!m_watcher.files().contains(m_themePath)) {
            m_watcher.addPath(m_themePath);
        }
        QFile file(m_themePath);
        if (file.open(QIODevice::ReadOnly | QIODevice::Text)) {
            QMap<QString, QColor> colors;
            QTextStream in(&file);
            const QRegularExpression re(QStringLiteral(R"re(^\s*([a-zA-Z0-9_]+)\s*=\s*"(#[0-9a-fA-F]{6})")re"));
            while (!in.atEnd()) {
                const QString line = in.readLine();
                const auto m = re.match(line);
                if (m.hasMatch()) {
                    colors.insert(m.captured(1), QColor(m.captured(2)));
                }
            }
            if (colors.contains(QStringLiteral("background"))) {
                m_background = colors.value(QStringLiteral("background"));
                const bool isDark = m_background.lightness() < 128;
                m_surface = adjustLightness(m_background, isDark ? 12 : 8);
                m_surfaceAlt = adjustLightness(m_background, isDark ? 22 : -12);
                m_border = adjustLightness(m_background, isDark ? 36 : -28);
            }
            if (colors.contains(QStringLiteral("foreground"))) {
                m_foreground = colors.value(QStringLiteral("foreground"));
                m_muted = m_foreground;
                m_muted.setAlphaF(0.62);
            }
            if (colors.contains(QStringLiteral("accent"))) {
                m_accent = colors.value(QStringLiteral("accent"));
            } else if (colors.contains(QStringLiteral("color4"))) {
                m_accent = colors.value(QStringLiteral("color4"));
            }
            m_onAccent = m_accent.lightness() > 140
                             ? QColor(QStringLiteral("#000000"))
                             : QColor(QStringLiteral("#F9F6F0"));
            if (colors.contains(QStringLiteral("color2"))) {
                m_success = colors.value(QStringLiteral("color2"));
            }
            if (colors.contains(QStringLiteral("color3"))) {
                m_warning = colors.value(QStringLiteral("color3"));
            }
            if (colors.contains(QStringLiteral("color1"))) {
                m_danger = colors.value(QStringLiteral("color1"));
            }
        }
    }
    emit themeChanged();
}
