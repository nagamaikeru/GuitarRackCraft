// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise actual launcher control flow without requiring Android or Wine.
#include "launcher/WineHostProcess.h"
#include <filesystem>
#include <fstream>
#include <iostream>
#include <cassert>
#include <unistd.h>
namespace fs=std::filesystem;
int main(int argc, char** argv) {
 assert(argc == 2);
 auto root=fs::absolute(argv[1])/"installer-boot";
 fs::create_directories(root/"wine/bin");
 fs::create_directories(root/"cache");
 auto wine=root/"wine/bin/wine";
 std::ofstream(wine) << "#!/bin/sh\ncase \"$1\" in\n*/wineboot.exe) exit ${BOOT_STATUS:-1};;\n*/rpcss.exe) printf '%s' \"$DISPLAY\" > \"$WINEPREFIX/rpc-called\"; exit 0;;\n*/reg.exe) exit 0;;\n*/installer.exe) printf '%s' \"$DISPLAY\" > \"$WINEPREFIX/installer-display\"; exit 0;;\n*) exit 0;;\nesac\n";
 fs::permissions(wine,fs::perms::owner_all);
 std::ofstream(root/"wine/.vstpoc-ready")<<(root/"libs").string()<<"\n";
 auto test=[&](const char* name, const char* role, bool rpc, int code, bool expected, bool expectRpc) {
   auto prefix=root/name;
   fs::create_directories(prefix/"drive_c/windows/system32");
   if(rpc) std::ofstream(prefix/"drive_c/windows/system32/rpcss.exe")<<"test";
   setenv("BOOT_STATUS",std::to_string(code).c_str(),1);
   WineHostProcess::Config cfg{};
   cfg.nativeLibDir=(root/"libs").string();
   cfg.cacheDir=(root/"cache").string();
   cfg.wineBinary=wine.string(); cfg.winePrefix=prefix.string();
   cfg.displayNumber=99; cfg.logSuffix=role;
   WineHostProcess process(cfg);
   assert(process.bootstrapServices()==expected);
   assert(fs::exists(prefix/"rpc-called")==expectRpc);
   assert(fs::exists(prefix/".vstpoc_services_booted_v1")==expected);
   if(expectRpc) {std::ifstream f(prefix/"rpc-called"); std::string d; f>>d; assert(d=="127.0.0.1:99");}
   std::cout<<name<<" OK\n";
 };
 test("installer_failure","installer",true,1,false,false);
 test("missing_rpc","installer",false,1,false,false);
 test("plugin_failure","p1",true,1,false,false);
 test("normal_success","installer",true,0,true,true);
 // The 11/30 launcher honors the developer environment file on actual
 // installer launch. Boot services retain their own display configuration.
 std::ofstream(root/"cache/wine_env.txt")<<"DISPLAY=127.0.0.1:777\n";
 auto prefix=root/"normal_success";
 auto exe=prefix/"installer.exe";
 std::ofstream(exe)<<"fake";
 WineHostProcess::Config cfg{};
 cfg.nativeLibDir=(root/"libs").string();
 cfg.cacheDir=(root/"cache").string();
 cfg.wineBinary=wine.string(); cfg.winePrefix=prefix.string();
 cfg.primaryExe=exe.string(); cfg.displayNumber=99; cfg.logSuffix="installer";
 WineHostProcess process(cfg);
 assert(process.start());
 int code=-2;
 for(int i=0; i<100 && code==-2; ++i) {
    usleep(10000); code=process.pollExitCode();
 }
 assert(code==0);
 std::ifstream f(prefix/"installer-display"); std::string d; f>>d;
 assert(d=="127.0.0.1:777");
 assert(process.pid()==-1);
 std::cout<<"installer_display OK\n";
}
