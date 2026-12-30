#pragma once

#include <QByteArray>
#include <QLabel>
#include <QPushButton>
#include <QStringList>
#include <QThread>
#include <QVBoxLayout>
#include <QWidget>
#include <functional>
#include <vector>

#include "client.h"

namespace ocl::gui {

/** Says what is missing on this PC and puts it right where it can. */
class SetupPage : public QWidget {
public:
    explicit SetupPage(std::function<bool()> client_runs);
    ~SetupPage() override;

    /** Looks at the PC on another thread, which takes some seconds. */
    void check();
    void show_checks(const std::vector<server::Check>& checks);

private:
    void change_driver(bool add);
    void install_rules();
    void make_report();
    void say(const QString& text) { message_->setText(text); }
    /** Runs a program without blocking the window. `done` gets its exit code (-1: it did not start) and its output. */
    void run(const QString& program, const QStringList& arguments, std::function<void(int, QByteArray)> done);

    const std::function<bool()> client_runs_;
    QVBoxLayout* list_;
    QLabel* message_;
    QPushButton* check_;
    QThread* thread_ = nullptr;
};

}  // namespace ocl::gui
