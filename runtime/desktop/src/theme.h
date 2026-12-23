#pragma once
#include <QFileSystemWatcher>
#include <QJsonObject>
#include <QTranslator>

class Theme : public QTranslator {
    Q_OBJECT
    Q_PROPERTY(QString accent MEMBER accent NOTIFY changed)
    Q_PROPERTY(int radius MEMBER radius NOTIFY changed)

public:
    Theme();
    bool isEmpty() const override { return false; }
    QString translate(const char *, const char *source, const char *, int) const override;

signals:
    void changed();

private:
    void reload();
    QFileSystemWatcher watcher;
    QString accent;
    int radius = 0;
    QJsonObject messages;
};
