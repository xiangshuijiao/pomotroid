// Prevents additional console window on Windows in release, DO NOT REMOVE!!
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    pomotroid_lib::lifecycle::detach_from_launcher();
    pomotroid_lib::run()
}
