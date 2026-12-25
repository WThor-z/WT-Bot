#pragma once

#include <QObject>
#include <QElapsedTimer>
#include <QTimer>
#include <QVariantMap>

// Suspend can pause the monotonic timer. Setting the clock back must
// never extend the lifetime past the original five minutes.
inline int remainingInviteSeconds(qint64 runningMs, qint64 wallMs) {
    const auto elapsed = qMax(runningMs, wallMs);
    return elapsed >= 300000 ? 0 : 300 - int(elapsed / 1000);
}

// The window owns no chat state or model credentials. All requests use the
// same local control socket as the Rust CLI.
class Backend : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap info MEMBER info NOTIFY changed)
    Q_PROPERTY(QString error MEMBER error NOTIFY changed)
    Q_PROPERTY(bool busy MEMBER busy NOTIFY changed)
    Q_PROPERTY(QString qr MEMBER qr NOTIFY changed)
    Q_PROPERTY(int remaining MEMBER remaining NOTIFY changed)

public:
    explicit Backend(QObject *parent = nullptr);
    Q_INVOKABLE void setRunning(bool start);
    Q_INVOKABLE void refresh();
    Q_INVOKABLE void pair(bool manage);
    Q_INVOKABLE QString relayEndpoint(const QString &code) const;
    Q_INVOKABLE void enroll(const QString &code);
    Q_INVOKABLE void copyInvite();
    Q_INVOKABLE void hideInvite();
    Q_INVOKABLE void openApk();
    Q_INVOKABLE void openModels();

public slots:
    Q_SCRIPTABLE void activate();

signals:
    void activated();
    void changed();

private:
    QVariantMap info;
    QString error, qr, invitation;
    bool busy = false, polling = false;
    int remaining = 0;
    QTimer poll, countdown;
    int inviteSeconds() const;
    QElapsedTimer issued;
    qint64 issuedWall = 0;
    quint64 generation = 0;
};
