#include <QApplication>
#include <QIcon>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickStyle>

#include "DaemonClient.h"
#include "QrCodeItem.h"
#include "ThemeBridge.h"

int main(int argc, char *argv[]) {
    QApplication app(argc, argv);
    app.setApplicationName(QStringLiteral("Valise"));
    app.setOrganizationName(QStringLiteral("Valise"));
    app.setWindowIcon(QIcon(QStringLiteral(":/qt/qml/Valise/qml/valise-logo.svg")));
    QQuickStyle::setStyle(QStringLiteral("Basic"));

    qmlRegisterType<QrCodeItem>("Valise", 1, 0, "QrCode");

    QString apiBase = qEnvironmentVariable("VALISE_API", QStringLiteral("http://127.0.0.1:47748"));

    ThemeBridge theme;
    DaemonClient daemon(apiBase);

    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty(QStringLiteral("Theme"), &theme);
    engine.rootContext()->setContextProperty(QStringLiteral("Daemon"), &daemon);

    QObject::connect(
        &engine,
        &QQmlApplicationEngine::objectCreationFailed,
        &app,
        []() { QCoreApplication::exit(-1); },
        Qt::QueuedConnection);

    engine.loadFromModule(QStringLiteral("Valise"), QStringLiteral("Main"));
    return app.exec();
}
