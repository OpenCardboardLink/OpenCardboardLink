#pragma once

#include <QCheckBox>
#include <QLabel>
#include <QMainWindow>
#include <QPlainTextEdit>
#include <QPushButton>
#include <QTabWidget>
#include <QWidget>

#include "running_client.h"
#include "settings_page.h"
#include "setup_page.h"

namespace ocl::gui {

/** A coloured dot in front of a line of text, which says the same in words. */
class Dot : public QWidget {
public:
    enum State { Off, Waiting, Good, Bad };
    explicit Dot(State state = Off);
    void set(State state);

protected:
    void paintEvent(QPaintEvent*) override;

private:
    State state_;
};

class Window : public QMainWindow {
public:
    /** The settings in `options` are read again from the file at each start. */
    explicit Window(const server::Options& options);

    void start();
    void stop();
    bool running() const { return client_.running(); }
    /** Brings the page up to date. A timer calls it. */
    void refresh();

private:
    struct Line {
        Dot* dot;
        QLabel* text;
    };
    QWidget* make_status_page();
    void show_line(const Line& line, Dot::State state, const QString& text);

    server::Options options_;
    RunningClient client_;
    QString problem_;  // why it did not start

    Line phone_, steamvr_, video_, joycons_;
    QLabel *measured_, *hint_;
    QPushButton *start_stop_, *open_steamvr_;
    QCheckBox* pattern_;
    QPlainTextEdit* log_;
    SetupPage* setup_;
    bool setup_checked_ = false;
    QTabWidget* tabs_;
};

}  // namespace ocl::gui
