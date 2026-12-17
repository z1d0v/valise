#include "ThemeBridge.h"

#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QRegularExpression>
#include <QTextStream>

static QColor adjustLightness(const QColor &base, int delta) {
    QColor c = base.toHsl();
    int l = qBound(0, c.lightness() + delta, 255);
    c.setHsl(c.hue(), c.saturation(), l, c.alpha());
    return c.toRgb();
}

ThemeBridge::ThemeBridge(QObject *parent) : QObject(parent) {
    m_themePath = QDir::homePath() + QStringLiteral("/.config/omarchy/current/theme/colors.toml");
    connect(&m_watcher, &QFileSystemWatcher::fileChanged, this, &ThemeBridge::reload);
    connect(&m_watcher, &QFileSystemWatcher::directoryChanged, this, &ThemeBridge::reload);

    const QString themeDir = QDir::homePath() + QStringLiteral("/.config/omarchy/current/theme");
    if (QDir(themeDir).exists()) {
        m_watcher.addPath(themeDir);
    }
    reload();
}

void ThemeBridge::reload() {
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
                m_surface = adjustLightness(m_background, isDark ? 12 : -10);
                m_surfaceAlt = adjustLightness(m_background, isDark ? 22 : -18);
                m_border = adjustLightness(m_background, isDark ? 36 : -32);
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
