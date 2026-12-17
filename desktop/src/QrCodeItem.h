#pragma once

#include <QColor>
#include <QQuickPaintedItem>
#include <QString>
#include <vector>

class QrCodeItem : public QQuickPaintedItem {
    Q_OBJECT
    Q_PROPERTY(QString payload READ payload WRITE setPayload NOTIFY payloadChanged)
    Q_PROPERTY(QColor foreground READ foreground WRITE setForeground NOTIFY colorsChanged)
    Q_PROPERTY(QColor background READ background WRITE setBackground NOTIFY colorsChanged)

public:
    explicit QrCodeItem(QQuickItem *parent = nullptr);

    QString payload() const { return m_payload; }
    void setPayload(const QString &p);

    QColor foreground() const { return m_fg; }
    void setForeground(const QColor &c);

    QColor background() const { return m_bg; }
    void setBackground(const QColor &c);

    void paint(QPainter *painter) override;

signals:
    void payloadChanged();
    void colorsChanged();

private:
    void regenerate();

    QString m_payload;
    QColor m_fg{QStringLiteral("#0d1117")};
    QColor m_bg{QStringLiteral("#ffffff")};
    int m_size = 0;
    std::vector<uint8_t> m_modules;
};
