#pragma once

#include <QObject>
#include <QElapsedTimer>
#include <QTimer>
#include <QVariantMap>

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
    Q_INVOKABLE void copyInvite();
    Q_INVOKABLE void hideInvite();
    Q_INVOKABLE void openApk();

public slots:
    Q_SCRIPTABLE void activate() { emit activated(); }

signals:
    void activated();
    void changed();

private:
    QVariantMap info;
    QString error, qr, invitation;
    bool busy = false, polling = false;
    int remaining = 0;
    QTimer poll, countdown;
    QElapsedTimer issued;
    quint64 generation = 0;
};
