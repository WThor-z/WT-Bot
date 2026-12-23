QT += core gui widgets
CONFIG += c++17 release
TARGET = wtbot-tray
TEMPLATE = app
SOURCES += src/tray.cpp
icons.files = packaging/wtbot-desktop.svg
RESOURCES += icons
