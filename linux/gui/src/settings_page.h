#pragma once

#include <QCheckBox>
#include <QComboBox>
#include <QDoubleSpinBox>
#include <QLabel>
#include <QWidget>
#include <functional>
#include <string>
#include <utility>
#include <vector>

#include "config.h"

namespace ocl::gui {

/** Edits client.conf. What the user wrote there by hand stays. */
class SettingsPage : public QWidget {
public:
    /** `saved` is called after the file was changed. */
    SettingsPage(std::string path, std::function<void()> saved);

    void load();
    /** Returns what went wrong, or nothing. */
    QString save();

private:
    /** The settings as they are in the file. An empty value means the default, which is not written down. */
    std::vector<std::pair<std::string, std::string>> values() const;

    const std::string path_;
    QCheckBox *automatic_rate_, *wifi_, *joycons_, *arm_model_;
    QDoubleSpinBox *rate_, *eye_height_, *hand_speed_, *body_speed_, *deadzone_, *pitch_;
    QComboBox *codec_, *encoder_;
    QLabel* message_;
};

}  // namespace ocl::gui
