#include "backend.h"
#include "theme.h"
#include <QGuiApplication>
#include <QTemporaryDir>
#include <QJsonDocument>
#include <QJsonArray>
#include <QLocalServer>
#include <QLocalSocket>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickItem>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QTest>
#include <QSignalSpy>
#include <QtEndian>

class DesktopTest : public QObject {
    Q_OBJECT
private slots:
    void inviteExpiryAcrossSuspend() {
        QCOMPARE(remainingInviteSeconds(3000, 5000), 295);
        QCOMPARE(remainingInviteSeconds(3000, 305000), 0);
        QCOMPARE(remainingInviteSeconds(299999, -60000), 1);
        QCOMPARE(remainingInviteSeconds(300000, -60000), 0);
    }

    void reactivateStoppedService() {
        QTemporaryDir bin;
        QVERIFY(bin.isValid());
        QFile command(bin.filePath("systemctl"));
        QVERIFY(command.open(QIODevice::WriteOnly));
        command.write("#!/bin/sh\necho \"$@\" > \"$0.args\"\nexit 1\n");
        command.close();
        QVERIFY(command.setPermissions(QFile::ReadOwner | QFile::ExeOwner));
        const auto path = qgetenv("PATH");
        qputenv("PATH", bin.path().toUtf8());
        Backend backend;
        QSignalSpy activation(&backend, &Backend::activated);
        backend.activate();
        QTRY_VERIFY(!backend.property("busy").toBool());
        qputenv("PATH", path);
        QCOMPARE(activation.count(), 1);
        QFile args(command.fileName() + ".args");
        QVERIFY(args.open(QIODevice::ReadOnly));
        QCOMPARE(args.readAll().trimmed(), QByteArray("--user start wtbot-runtime.service"));
    }

    void pairFromWindow() {
        QCOMPARE(qEnvironmentVariable("XDG_DATA_HOME"), QDir::homePath() + "/test-data");
        const auto data = QDir::homePath() + "/test-data/wtbot";
        QVERIFY(QDir().mkpath(data));
        QLocalServer server;
        QVERIFY(server.listen(data + "/runtime.sock"));
        bool paired = false, connected = false;
        QJsonObject invitation;
        connect(&server, &QLocalServer::newConnection, this, [&] {
            auto s = server.nextPendingConnection();
            connect(s, &QLocalSocket::disconnected, s, &QObject::deleteLater);
            connect(s, &QLocalSocket::readyRead, s, [&, s] {
                if (s->bytesAvailable() < 4) return;
                const auto size = qFromBigEndian<quint32>(s->peek(4).constData());
                if (s->bytesAvailable() < 4 + size) return;
                const auto cmd = QJsonDocument::fromJson(s->readAll().mid(4)).object();
                QJsonValue reply;
                const auto action = cmd["command"].toString();
                if (action == "status") reply = QJsonObject{{"activeWork", 0}, {"workerPid", QJsonValue::Null},
                    {"relay", connected ? QJsonObject{{"state", "online"}, {"enrolled",true}} : QJsonObject{}}};
                if (action == "models") reply = QJsonArray{QJsonObject{{"modelId", "example-chat-model"}}};
                if (action == "devices") reply = paired ? QJsonArray{QJsonObject{}} : QJsonArray{};
                if (action == "pair") {
                    invitation = cmd;
                    reply = QString("wtbot2.") + QString(460, 'a');
                }
                const auto message = QJsonDocument(QJsonObject{{"data", reply}}).toJson(QJsonDocument::Compact);
                const auto length = qToBigEndian<quint32>(message.size());
                s->write(reinterpret_cast<const char *>(&length), 4);
                s->write(message);
                s->disconnectFromServer();
            });
        });
        Theme theme;
        qApp->installTranslator(&theme);
        Backend backend;
        QQmlApplicationEngine engine;
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.rootContext()->setContextProperty("appearance", &theme);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(QTest::qWaitForWindowExposed(window));
        auto pair = window->findChild<QQuickItem *>("pair");
        QVERIFY(pair);
        backend.refresh();
        auto save = [&](QString name) {
            QTest::qWait(160);
            const auto path = qEnvironmentVariable("WTBOT_CAPTURE_DIR");
            if (!path.isEmpty()) QVERIFY(window->grabWindow().save(path + "/" + name + ".png"));
        };
        auto join = window->findChild<QQuickItem *>("enroll");
        auto input = window->findChild<QQuickItem *>("relayCode");
        auto submit = window->findChild<QQuickItem *>("redeem");
        auto dialog = window->findChild<QObject *>("enrollDialog");
        QVERIFY(join && input && submit && dialog);
        QTRY_VERIFY(join->isVisible() && join->isEnabled());
        QVERIFY(!pair->isEnabled());
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier,
            join->mapToScene(join->boundingRect().center()).toPoint());
        QTRY_VERIFY(input->isVisible());
        input->setProperty("text", "wtbot2.phone-pairing-only");
        QVERIFY(!submit->isEnabled());
        auto token = QJsonDocument(QJsonObject{{"url", "wss://example.org/relay"},
            {"invite",QString(43,'a')}}).toJson(QJsonDocument::Compact);
        auto code = "wtrelay1." + token.toBase64(QByteArray::Base64UrlEncoding | QByteArray::OmitTrailingEquals);
        input->setProperty("text", QString::fromLatin1(code));
        QCOMPARE(backend.relayEndpoint(code),QString("wss://example.org/relay"));
        QTRY_VERIFY(submit->isEnabled());
        save("enroll");
        QTRY_VERIFY(dialog->property("opened").toBool());
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier,
            submit->mapToScene(submit->boundingRect().center()).toPoint());
        QFile restart(QDir::homePath()+"/restart.args");
        QTRY_VERIFY(restart.exists());
        QTRY_VERIFY(!backend.property("busy").toBool());
        QVERIFY(restart.open(QIODevice::ReadOnly));
        QCOMPARE(restart.readAll().trimmed(), QByteArray("--user restart wtbot-runtime.service"));
        QTRY_VERIFY(input->property("text").toString().isEmpty());
        connected = true;
        backend.refresh();
        QTRY_VERIFY(pair->isEnabled());
        save("desktop");
        auto configure = window->findChild<QQuickItem *>("configureModel");
        QVERIFY(configure && configure->isVisible() && configure->isEnabled());
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier,
            configure->mapToScene(configure->boundingRect().center()).toPoint());
        QTRY_VERIFY(QFileInfo::exists(QDir::homePath()+"/models.args"));
        QFile args(QDir::homePath()+"/models.args");
        QVERIFY(args.open(QIODevice::ReadOnly));
        QVERIFY(args.readAll().contains("worker/dist/editor.js"));
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier,
            pair->mapToScene(pair->boundingRect().center()).toPoint());
        QTRY_VERIFY(!backend.property("qr").toString().isEmpty());
        QVERIFY(invitation["relay"].toBool());
        QVERIFY(!invitation["manageBots"].toBool());
        save("pair");
        paired = true;
        QTRY_VERIFY_WITH_TIMEOUT(backend.property("qr").toString().isEmpty(), 6000);
        QCOMPARE(backend.property("info").toMap().value("devices").toInt(), 1);
    }
};

QTEST_MAIN(DesktopTest)
#include "desktop.moc"
