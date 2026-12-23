QT += core gui concurrent network qml quick quickcontrols2 dbus
CONFIG += c++17 release
TARGET = wtbot-desktop
TEMPLATE = app
LIBS += -lqrencode
SOURCES += src/main.cpp src/backend.cpp src/theme.cpp
HEADERS += src/backend.h src/theme.h
RESOURCES += src/resources.qrc
