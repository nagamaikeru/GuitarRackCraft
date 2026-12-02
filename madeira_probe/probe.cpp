// SPDX-License-Identifier: GPL-3.0-or-later
// Madeira Phase 1: standalone Windows x64 VST3 loader probe.
// Hosting sequence adapted from GuitarRackCraft's vst3_host.cpp.
// No Android IPC, audio device, GUI, exception skipping, or DSP substitution.
#include <windows.h>
#include <objbase.h>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>
#include <cstring>
#include <algorithm>
#include <cctype>
#include <cstdio>
#include "pluginterfaces/base/funknown.h"
#include "pluginterfaces/base/ipluginbase.h"
#include "pluginterfaces/vst/ivstcomponent.h"
#include "pluginterfaces/vst/ivstaudioprocessor.h"
#include "public.sdk/source/vst/hosting/module.h"
#include "public.sdk/source/vst/hosting/hostclasses.h"

using namespace Steinberg;
using namespace Steinberg::Vst;
namespace fs = std::filesystem;

static std::ofstream logFile;
static HANDLE crashFile=INVALID_HANDLE_VALUE;
// Observe access violations only. Never skip the faulting instruction or resume execution.
static LONG CALLBACK observeException(EXCEPTION_POINTERS* p) {
    if (!p || !p->ExceptionRecord || !p->ContextRecord ||
        p->ExceptionRecord->ExceptionCode != EXCEPTION_ACCESS_VIOLATION ||
        crashFile==INVALID_HANDLE_VALUE) return EXCEPTION_CONTINUE_SEARCH;
    const auto* e=p->ExceptionRecord;
    const auto* c=p->ContextRecord;
    char line[512];
    int n=std::snprintf(line,sizeof(line),
        "AV tid=%lu rip=%llx rsp=%llx rcx=%llx rdx=%llx r8=%llx r9=%llx operation=%llu address=%llx\n",
        static_cast<unsigned long>(GetCurrentThreadId()),
        static_cast<unsigned long long>(c->Rip),static_cast<unsigned long long>(c->Rsp),
        static_cast<unsigned long long>(c->Rcx),static_cast<unsigned long long>(c->Rdx),
        static_cast<unsigned long long>(c->R8),static_cast<unsigned long long>(c->R9),
        static_cast<unsigned long long>(e->NumberParameters>0?e->ExceptionInformation[0]:0),
        static_cast<unsigned long long>(e->NumberParameters>1?e->ExceptionInformation[1]:0));
    if (n>0 && n<static_cast<int>(sizeof(line))) {
        DWORD written=0;
        WriteFile(crashFile,line,static_cast<DWORD>(n),&written,nullptr);
        FlushFileBuffers(crashFile);
    }
    return EXCEPTION_CONTINUE_SEARCH;
}
static void log(const std::string& s) {
    std::cerr << "[madeira-vst3-probe] " << s << std::endl;
    if (logFile) logFile << s << std::endl;
}
static std::string lower(std::string s) {
    std::transform(s.begin(), s.end(), s.begin(), [](unsigned char c){return static_cast<char>(std::tolower(c));});
    return s;
}
static std::vector<fs::path> discover(const fs::path& root) {
    std::vector<fs::path> hits;
    std::error_code ec;
    fs::recursive_directory_iterator it(root, fs::directory_options::skip_permission_denied, ec), end;
    if (ec) { log("scan unavailable: " + root.u8string() + " " + ec.message()); return hits; }
    while (it != end) {
        auto p=it->path();
        if (lower(p.extension().u8string())==".vst3") {
            if (lower(p.filename().u8string()).find("hpl")!=std::string::npos) hits.push_back(p);
            it.disable_recursion_pending();
        }
        it.increment(ec);
        if (ec) { log("scan error: "+ec.message()); break; }
    }
    return hits;
}
static int probe(const std::string& path) {
    HostApplication host; // lifetime extends past module destruction
    log("STAGE module_load_begin: "+path);
    std::string err;
    auto module=VST3::Hosting::Module::create(path,err);
    if (!module) {log("FAIL module_load: "+err); return 20;}
    log("STAGE module_load_ok: "+module->getName());
    auto factory=module->getFactory();
    IPluginFactory* pf=factory.get();
    if (!pf) {log("FAIL no_factory");return 21;}
    {
        FUnknownPtr<IPluginFactory3> f3(pf);
        log(std::string("factory3_available=")+(f3?"1":"0"));
        if(f3) {
            log("STAGE factory_host_context_begin");
            auto hr=f3->setHostContext(&host);
            log("factory_host_context_result="+std::to_string(hr));
        }
    }
    FUID cid;
    bool found=false;
    auto n=pf->countClasses();
    log("factory_classes="+std::to_string(n));
    for(int32 i=0;i<n;++i) {
        PClassInfo info{};
        if(pf->getClassInfo(i,&info)!=kResultOk)continue;
        log("class="+std::to_string(i)+" category="+info.category+" name="+info.name);
        if(!found && std::strcmp(info.category,kVstAudioEffectClass)==0){cid=FUID::fromTUID(info.cid);found=true;}
    }
    if(!found){log("FAIL no_audio_class");return 22;}
    IComponent* c=nullptr;
    log("STAGE component_create_begin");
    auto rc=pf->createInstance(cid,IComponent::iid,reinterpret_cast<void**>(&c));
    if(rc!=kResultOk || !c){log("FAIL component_create result="+std::to_string(rc));return 23;}
    log("STAGE component_create_ok");
    log("STAGE component_initialize_begin");
    rc=c->initialize(&host);
    if(rc!=kResultOk){log("FAIL component_initialize result="+std::to_string(rc));c->release();return 24;}
    log("STAGE component_initialize_ok");
    int status=0;
    {
        FUnknownPtr<IAudioProcessor> processor(c);
        if(!processor){log("FAIL no_audio_processor");status=25;}
        else {
            log("STAGE audio_processor_ok");
            log("float32_supported="+std::to_string(processor->canProcessSampleSize(kSample32)==kResultTrue));
            log("float64_supported="+std::to_string(processor->canProcessSampleSize(kSample64)==kResultTrue));
            for(auto dir:{kInput,kOutput}) {
                auto count=c->getBusCount(kAudio,dir);
                std::string label=dir==kInput?"input":"output";
                log(label+"_audio_buses="+std::to_string(count));
                for(int32 i=0;i<count;++i) {
                    BusInfo info{};
                    auto br=c->getBusInfo(kAudio,dir,i,info);
                    log(label+"_bus="+std::to_string(i)+" result="+std::to_string(br)+" channels="+std::to_string(info.channelCount)+" type="+std::to_string(info.busType));
                }
            }
        }
    }
    log("STAGE component_terminate_begin");
    auto term=c->terminate();
    c->release();
    log("component_terminate_result="+std::to_string(term));
    if(term!=kResultOk && status==0)status=26;
    return status;
}
int main(int argc,char** argv) {
    wchar_t exe[32768]{};
    DWORD len=GetModuleFileNameW(nullptr,exe,32768);
    if(!len || len>=32768)return 90;
    auto dir=fs::path(exe).parent_path();
    logFile.open(dir/"probe.log",std::ios::trunc);
    if(!logFile)return 91;
    log("Madeira VST3 probe v0.1.1");
    log("architecture=x86_64 pointer_bits="+std::to_string(sizeof(void*)*8));
    if(argc==2 && std::string(argv[1])=="--self-test"){log("SELF_TEST_OK");return 0;}
    auto hr=CoInitializeEx(nullptr,COINIT_APARTMENTTHREADED);
    log("COM_initialize_result="+std::to_string(static_cast<long>(hr)));
    if(FAILED(hr) && hr!=RPC_E_CHANGED_MODE){log("FAIL COM");return 12;}
    MSG msg{};
    PeekMessageW(&msg,nullptr,0,0,PM_NOREMOVE); // create the normal Win32 thread message queue
    log("STAGE win32_message_queue_ready");
    crashFile=CreateFileW((dir/L"exception.log").c_str(),GENERIC_WRITE,FILE_SHARE_READ,nullptr,CREATE_ALWAYS,FILE_ATTRIBUTE_NORMAL,nullptr);
    PVOID observer=AddVectoredExceptionHandler(1,observeException);
    log(std::string("exception_observer=")+(observer&&crashFile!=INVALID_HANDLE_VALUE?"ready":"unavailable"));
    int status=99;
    try {
        std::string path;
        if(argc>=2)path=argv[1];
        else {
            std::ifstream in(dir/"plugin.txt");
            std::getline(in,path);
            if(!path.empty()&&path.back()=='\r')path.pop_back();
            if(path.size()>=3&&path.substr(0,3)=="\xEF\xBB\xBF")path.erase(0,3);
            if(path.size()>=2&&path.front()=='"'&&path.back()=='"')path=path.substr(1,path.size()-2);
        }
        if(path.empty()) {
            auto hits=discover(fs::path(L"C:\\Program Files\\Common Files\\VST3"));
            for(const auto& p:hits)log("candidate="+p.u8string());
            if(hits.size()==1)path=hits.front().u8string();
            else {log("FAIL specify one VST3 bundle path in plugin.txt beside the EXE");status=10;}
        }
        if(!path.empty()) status=probe(path);
    } catch(const std::exception& e) {log(std::string("FAIL exception: ")+e.what());status=50;}
    catch(...) {log("FAIL unknown C++ exception");status=51;}
    if(observer)RemoveVectoredExceptionHandler(observer);
    if(crashFile!=INVALID_HANDLE_VALUE)CloseHandle(crashFile);
    if(SUCCEEDED(hr))CoUninitialize();
    log("FINAL status="+std::to_string(status));
    if(status==0)log("PROBE_OK (load and initialize only; DSP and licensing not verified)");
    return status;
}
