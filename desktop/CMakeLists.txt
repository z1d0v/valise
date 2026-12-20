cmake_minimum_required(VERSION 3.22)
file(READ "${CMAKE_CURRENT_SOURCE_DIR}/../VERSION" VALISE_VERSION)
string(STRIP "${VALISE_VERSION}" VALISE_VERSION)
project(valise-desktop VERSION ${VALISE_VERSION} LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)

find_package(Qt6 REQUIRED COMPONENTS Quick QuickControls2 Network Gui Svg Widgets DBus)

qt_standard_project_setup(REQUIRES 6.5)
qt_policy(SET QTP0004 NEW)

qt_add_executable(valise-desktop
    src/main.cpp
    src/ThemeBridge.h
    src/ThemeBridge.cpp
    src/DaemonClient.h
    src/DaemonClient.cpp
    src/PortalFilePicker.h
    src/PortalFilePicker.cpp
    src/QrCodeItem.h
    src/QrCodeItem.cpp
)

qt_add_qml_module(valise-desktop
    URI Valise
    VERSION 1.0
    QML_FILES
        qml/Main.qml
        qml/Glyph.qml
        qml/HelpOverlay.qml
        qml/QuickLookOverlay.qml
    RESOURCES
        qml/valise-logo.svg
)

target_compile_definitions(valise-desktop PRIVATE VALISE_VERSION="${VALISE_VERSION}")

target_link_libraries(valise-desktop PRIVATE
    Qt6::Quick
    Qt6::QuickControls2
    Qt6::Network
    Qt6::Gui
    Qt6::Svg
    Qt6::Widgets
    Qt6::DBus
)
