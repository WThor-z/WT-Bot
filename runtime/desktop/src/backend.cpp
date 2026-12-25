#include "backend.h"

#include <QBuffer>
#include <QClipboard>
#include <QDesktopServices>
#include <QDir>
#include <QDateTime>
#include <QFutureWatcher>
#include <QGuiApplication>
#include <QImage>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocalSocket>
#include <QProcess>
#include <QUrl>
#include <QtConcurrentRun>
#include <QtEndian>
#include <qrencode.h>

namespace {
// One short-lived connection per command. Bound both the reply and the
// total wait. The event loop never waits for a service or a network route.
QJsonValue call(QJsonObject command) {
    QLocalSocket socket;
    socket.setReadBufferSize(8 * 1024 * 1024 + 4);
    const auto legacy = QDir::homePath() + "/.local/share/wtbot";
    const auto base = qEnvironmentVariable("XDG_DATA_HOME");
    const auto configured = base + "/wtbot";
    const bool useLegacy = !QDir::isAbsolutePath(base) ||
        (!QFileInfo::exists(configured + "/host.sqlite") && QFileInfo::exists(legacy + "/host.sqlite"));
    socket.connectToServer((useLegacy ? legacy : configured) + "/runtime.sock");
    if (!socket.waitForConnected(800)) return {};
    const auto payload = QJsonDocument(command).toJson(QJsonDocument::Compact);
    const auto size = qToBigEndian<quint32>(payload.size());
    socket.write(reinterpret_cast<const char *>(&size), sizeof(size));
    socket.write(payload);
    socket.flush();
    QDeadlineTimer deadline(2000);
    auto read = [&](qint64 length) {
        while (socket.bytesAvailable() < length) {
            if (deadline.hasExpired() || !socket.waitForReadyRead(deadline.remainingTime()))
                return QByteArray();
        }
        return socket.read(length);
    };
    const auto header = read(4);
    if (header.size() != 4) return {};
    const quint32 length = qFromBigEndian<quint32>(header.constData());
    if (!length || length > 8 * 1024 * 1024) return {};
    return QJsonDocument::fromJson(read(length)).object().value("data");
}

template<typename Work, typename Done>
void async(QObject *parent, Work work, Done done) {
    using T = decltype(work());
    auto watcher = new QFutureWatcher<T>(parent);
    QObject::connect(watcher, &QFutureWatcher<T>::finished, parent, [watcher, done] {
        watcher->deleteLater();
        done(watcher->result());
    });
    watcher->setFuture(QtConcurrent::run(work));
}

QVariantMap status() {
    auto data = call({{"command", "status"}}).toObject();
    if (!data.contains("workerPid")) return {};
    auto result = data.toVariantMap();
    const auto relay = data.value("relay").toObject().value("state").toString();
    result["route"] = relay;
    result.remove("relay");
    const auto address = data.value("listen").toString().section(':', 0, -2);
    if (!address.isEmpty() && address != "0.0.0.0" && !address.startsWith("127.") && !address.contains(':'))
        result["host"] = address;
    const auto devices = call({{"command", "devices"}});
    if (devices.isArray()) result["devices"] = devices.toArray().size();
    const auto models = call({{"command", "models"}}).toArray();
    QStringList names;
    for (const auto model : models) names << model.toObject().value("modelId").toString();
    result["models"] = names.join(", ");
    return result;
}

// Keep the short-lived invitation out of files, command lines and logs.
QString qrSource(const QByteArray &text) {
    if (text.size() > 2048 || !(text.startsWith("wtbot1.") || text.startsWith("wtbot2."))) return {};
    auto code = QRcode_encodeString8bit(text.constData(), 0, QR_ECLEVEL_M);
    if (!code) return {};
    QImage image(code->width + 8, code->width + 8, QImage::Format_Grayscale8);
    image.fill(255);
    for (int y = 0; y < code->width; ++y)
        for (int x = 0; x < code->width; ++x)
            if (code->data[y * code->width + x] & 1) image.scanLine(y + 4)[x + 4] = 0;
    QRcode_free(code);
    QBuffer buffer;
    buffer.open(QIODevice::WriteOnly);
    if (!image.save(&buffer, "PNG")) return {};
    return "data:image/png;base64," + QString::fromLatin1(buffer.data().toBase64());
}
}

Backend::Backend(QObject *parent) : QObject(parent) {
    connect(&poll, &QTimer::timeout, this, &Backend::refresh);
    poll.start(4000);
    connect(&countdown, &QTimer::timeout, this, [this] {
        remaining = inviteSeconds();
        if (remaining == 0) hideInvite();
        else emit changed();
    });
}

int Backend::inviteSeconds() const {
    return remainingInviteSeconds(issued.elapsed(), QDateTime::currentMSecsSinceEpoch() - issuedWall);
}

void Backend::activate() {
    if (!qr.isEmpty() && !inviteSeconds()) hideInvite();
    if (info.isEmpty()) setRunning(true);
    emit activated();
}

void Backend::refresh() {
    if (polling || busy) return;
    polling = true;
    async(this, status, [this, revision = generation](const QVariantMap &next) {
        polling = false;
        if (revision != generation) return;
        const auto previous = info;
        info = next;
        if (!qr.isEmpty() && (next.isEmpty() || (next.contains("devices") &&
            next["devices"].toInt() > previous.value("devices").toInt()))) hideInvite();
        if (next != previous) emit changed();
    });
}

void Backend::setRunning(bool start) {
    if (busy) return;
    ++generation;
    hideInvite();
    busy = true;
    error.clear();
    emit changed();
    async(this, [start] {
        QProcess command;
        command.start("systemctl", {"--user", start ? "start" : "stop", "wtbot-runtime.service"});
        if (!command.waitForFinished(35000) || command.exitCode() != 0) return false;
        if (start) {
            for (int i = 0; i < 40; ++i) {
                if (call({{"command", "status"}}).isObject()) return true;
                QThread::msleep(100);
            }
            return false;
        }
        return true;
    }, [this, start](bool ok) {
        busy = false;
        if (!ok) error = tr("Could not control the service. Check the user service log.");
        if (!start && ok) info.clear();
        refresh();
        emit changed();
    });
}

void Backend::pair(bool manage) {
    if (busy || info.isEmpty()) return;
    QJsonObject request{{"command", "pair"}, {"manageBots", manage}};
    if (info["route"] == "online") request.insert("relay", true);
    if (!info.value("host").toString().isEmpty()) request.insert("host", info["host"].toString());
    if (!request.contains("host") && !request.contains("relay")) return;
    ++generation;
    hideInvite();
    busy = true;
    error.clear();
    issued.start();
    issuedWall = QDateTime::currentMSecsSinceEpoch();
    emit changed();
    async(this, [request] { return call(request).toString(); }, [this](const QString &value) {
        busy = false;
        qr = qrSource(value.toUtf8());
        if (qr.isEmpty()) error = tr("Could not create an invitation. Check the connection.");
        else {
            invitation = value;
            remaining = inviteSeconds();
            if (remaining) countdown.start(1000);
            else hideInvite();
        }
        emit changed();
        refresh();
    });
}

void Backend::copyInvite() {
    if (invitation.isEmpty()) return;
    if (!inviteSeconds()) return hideInvite();
    QGuiApplication::clipboard()->setText(invitation);
}

void Backend::hideInvite() {
    countdown.stop();
    invitation.clear();
    qr.clear();
    remaining = 0;
    emit changed();
}

void Backend::openApk() {
    const auto dir = QCoreApplication::applicationDirPath() + "/Android";
    if (!QFileInfo::exists(dir + "/WT-Bot-Android.apk") ||
        !QDesktopServices::openUrl(QUrl::fromLocalFile(dir))) {
        error = tr("Cannot open the APK folder. Check the installation.");
        emit changed();
    }
}
