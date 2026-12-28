cmake_minimum_required(VERSION 3.20)
project(QishuiCookieTool LANGUAGES C)
add_executable(QishuiCookieTool WIN32 launcher.c)
set_target_properties(QishuiCookieTool PROPERTIES PREFIX "" OUTPUT_NAME "QishuiCookieTool")
