# The C++ part of DrFTPD 6.0. See README.md.
cmake_minimum_required(VERSION 3.16)
project(drftpd CXX)

set(DRFTPD_VERSION "6.0.0-SNAPSHOT" CACHE STRING "Version that master and slave report")

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    set(CMAKE_BUILD_TYPE RelWithDebInfo CACHE STRING "" FORCE)
endif()

find_package(OpenSSL 3.0 REQUIRED)
find_package(ZLIB REQUIRED)
find_package(Threads REQUIRED)
find_package(Git QUIET)

set(DRFTPD_COMMIT "")
if(Git_FOUND)
    execute_process(COMMAND ${GIT_EXECUTABLE} rev-parse --short HEAD WORKING_DIRECTORY ${CMAKE_CURRENT_SOURCE_DIR}
            OUTPUT_VARIABLE DRFTPD_COMMIT OUTPUT_STRIP_TRAILING_WHITESPACE ERROR_QUIET)
endif()
configure_file(src/version.h.in generated/version.h @ONLY)

add_compile_options(-Wall -Wextra)
option(DRFTPD_SANITIZE "Build with the address and undefined behaviour sanitizers" OFF)
if(DRFTPD_SANITIZE)
    add_compile_options(-fsanitize=address,undefined -fno-omit-frame-pointer)
    add_link_options(-fsanitize=address,undefined)
endif()
option(DRFTPD_TSAN "Build with the thread sanitizer" OFF)
if(DRFTPD_TSAN)
    add_compile_options(-fsanitize=thread)
    add_link_options(-fsanitize=thread)
endif()

# What the slave and the master both need
add_library(common STATIC src/crc32.cpp src/http.cpp src/javastream.cpp src/link.cpp src/net.cpp src/requests.cpp
        src/systeminfo.cpp src/tls.cpp src/util.cpp)
target_include_directories(common PUBLIC src ${CMAKE_CURRENT_BINARY_DIR}/generated)
target_link_libraries(common PUBLIC OpenSSL::SSL OpenSSL::Crypto ZLIB::ZLIB Threads::Threads)

add_library(slavecore STATIC src/diskselection.cpp src/media.cpp src/mediainfo.cpp src/messages.cpp
        src/slave.cpp src/speedtest.cpp src/srr.cpp src/srs.cpp src/storage.cpp src/transfer.cpp
        src/zipscript.cpp)
target_link_libraries(slavecore PUBLIC common)

add_library(mastercore STATIC
        src/master/accountrules.cpp src/master/accounts.cpp src/master/backup.cpp src/master/commands.cpp
        src/master/connections.cpp src/master/doctor.cpp src/master/filecommands.cpp src/master/files.cpp
        src/master/json.cpp src/master/listcommands.cpp src/master/logincommands.cpp src/master/master.cpp
        src/master/metadata.cpp src/master/nukes.cpp src/master/passwords.cpp src/master/pattern.cpp
        src/master/permissions.cpp src/master/plugins.cpp src/master/sections.cpp src/master/selection.cpp
        src/master/session.cpp src/master/sitecommands.cpp src/master/slavecommands.cpp src/master/slaves.cpp
        src/master/statscommands.cpp src/master/statuscommands.cpp src/master/text.cpp src/master/transfercommands.cpp
        src/master/usercommands.cpp src/master/vfs.cpp
        src/plugins/archive.cpp src/plugins/audiorules.cpp src/plugins/autofreespace.cpp src/plugins/autonuke.cpp
        src/plugins/bundled.cpp src/plugins/dailystats.cpp src/plugins/dupecheck.cpp src/plugins/find.cpp
        src/plugins/finddupes.cpp src/plugins/findoptions.cpp src/plugins/imdb.cpp src/plugins/jobs.cpp
        src/plugins/languages.cpp src/plugins/links.cpp src/plugins/lookup.cpp src/plugins/mediabar.cpp
        src/plugins/mirror.cpp src/plugins/moviesearch.cpp src/plugins/nukefilter.cpp src/plugins/plaintext.cpp
        src/plugins/prebw.cpp src/plugins/raceannouncer.cpp src/plugins/raceleader.cpp src/plugins/releases.cpp
        src/plugins/requests.cpp src/plugins/rescan.cpp src/plugins/rulescheck.cpp src/plugins/ruleset.cpp
        src/plugins/sitebot/announceconfig.cpp src/plugins/sitebot/bot.cpp src/plugins/sitebot/botconfig.cpp
        src/plugins/sitebot/connection.cpp src/plugins/sitebot/fish.cpp src/plugins/sitebot/irctext.cpp
        src/plugins/sitebot/limits.cpp src/plugins/sitebot/sasl.cpp src/plugins/sitebot/sitebot.cpp
        src/plugins/speedtests.cpp src/plugins/srrbuilder.cpp src/plugins/srrfile.cpp src/plugins/sysop.cpp
        src/plugins/traffic.cpp src/plugins/trial.cpp src/plugins/tvmaze.cpp src/plugins/tvshow.cpp
        src/plugins/zipscript.cpp src/plugins/zipscriptsettings.cpp)
target_include_directories(mastercore PUBLIC src/master include)
target_link_libraries(mastercore PUBLIC common ${CMAKE_DL_LIBS})

add_executable(drftpd-slave src/main.cpp)
target_link_libraries(drftpd-slave PRIVATE slavecore)

add_executable(drftpd-master src/master/main.cpp)
target_link_libraries(drftpd-master PRIVATE mastercore)

install(TARGETS drftpd-master drftpd-slave RUNTIME DESTINATION bin)
install(DIRECTORY include/drftpd DESTINATION include)

include(CTest)
if(BUILD_TESTING)
    add_executable(unit_test tests/unit_test.cpp tests/http_test.cpp tests/srr_test.cpp)
    target_link_libraries(unit_test PRIVATE slavecore)
    add_test(NAME unit COMMAND unit_test)

    add_library(example MODULE plugins/example.cpp)
    target_include_directories(example PRIVATE include)
    set_target_properties(example PROPERTIES PREFIX "" LIBRARY_OUTPUT_DIRECTORY plugins)

    add_executable(master_test tests/master_test.cpp tests/lookup_test.cpp tests/sitebot_test.cpp)
    target_link_libraries(master_test PRIVATE mastercore)
    add_test(NAME master COMMAND master_test)

    add_executable(site_test tests/site_test.cpp)
    target_link_libraries(site_test PRIVATE OpenSSL::SSL OpenSSL::Crypto ZLIB::ZLIB Threads::Threads)
    add_dependencies(site_test drftpd-master drftpd-slave example)
    add_test(NAME site COMMAND site_test ${CMAKE_CURRENT_BINARY_DIR} ${CMAKE_CURRENT_SOURCE_DIR}/..)

    # Needs a Java 25 on the PATH and a build of the Java part.
    set(DRFTPD_RUNTIME "${CMAKE_CURRENT_SOURCE_DIR}/../runtime" CACHE PATH "The runtime directory of a Java build")
    find_program(JAVA_PROGRAM java)
    if(JAVA_PROGRAM AND EXISTS "${DRFTPD_RUNTIME}/slave/build")
        add_executable(interop tests/interop.cpp)
        target_link_libraries(interop PRIVATE slavecore)
        add_test(NAME interop COMMAND ${CMAKE_CURRENT_SOURCE_DIR}/tests/interop.sh $<TARGET_FILE:interop>
                ${DRFTPD_RUNTIME} ${CMAKE_CURRENT_SOURCE_DIR}/tests)
    else()
        message(STATUS "No Java build found: the check against the Java classes is left out")
    endif()
endif()
