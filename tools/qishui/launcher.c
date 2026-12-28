#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <shellapi.h>
#include <stdio.h>
#include <wchar.h>

/*
 * QishuiCookieTool.exe - lightweight launcher for bridge-main.js.
 * This process stays alive while Node runs so the state.json pid stays valid
 * for MuoniumPlayer's ProcessHandle.of(pid).isAlive() reuse check.
 */
static int find_node(wchar_t *out, size_t cap) {
    wchar_t exePath[MAX_PATH];
    GetModuleFileNameW(NULL, exePath, MAX_PATH);
    wchar_t *slash = wcsrchr(exePath, L'\\');
    if (slash) *slash = L'\0';

    swprintf_s(out, cap, L"%s\\node.exe", exePath);
    if (GetFileAttributesW(out) != INVALID_FILE_ATTRIBUTES) return 1;

    return SearchPathW(NULL, L"node.exe", NULL, (DWORD)cap, out, NULL) > 0;
}

int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE hPrev, PWSTR lpCmdLine, int nCmdShow) {
    (void)hInstance; (void)hPrev; (void)lpCmdLine; (void)nCmdShow;

    int argc = 0;
    LPWSTR *args = CommandLineToArgvW(GetCommandLineW(), &argc);
    wchar_t exePath[MAX_PATH], scriptPath[MAX_PATH], nodePath[MAX_PATH];
    GetModuleFileNameW(NULL, exePath, MAX_PATH);
    wchar_t *slash = wcsrchr(exePath, L'\\');
    if (slash) *slash = L'\0';
    swprintf_s(scriptPath, MAX_PATH, L"%s\\bridge-main.js", exePath);

    if (!find_node(nodePath, MAX_PATH)) {
        fwprintf(stderr, L"QishuiCookieTool: node.exe not found (add Node.js to PATH or put node.exe beside this exe)\n");
        LocalFree(args);
        return 2;
    }
    if (GetFileAttributesW(scriptPath) == INVALID_FILE_ATTRIBUTES) {
        fwprintf(stderr, L"QishuiCookieTool: bridge-main.js not found\n");
        LocalFree(args);
        return 3;
    }

    size_t cap = 32768;
    wchar_t *cmd = (wchar_t *)calloc(cap, sizeof(wchar_t));
    if (!cmd) { LocalFree(args); return 4; }
    swprintf_s(cmd, cap, L"\"%s\" \"%s\"", nodePath, scriptPath);
    for (int i = 1; i < argc; i++) {
        size_t used = wcslen(cmd);
        swprintf_s(cmd + used, cap - used, L" \"%s\"", args[i]);
    }
    LocalFree(args);

    /* Node 22 fetch ignores HTTP(S)_PROXY unless NODE_USE_ENV_PROXY=1 */
    wchar_t proxyBuf[4];
    if (GetEnvironmentVariableW(L"HTTPS_PROXY", proxyBuf, 4) > 0
        || GetEnvironmentVariableW(L"https_proxy", proxyBuf, 4) > 0
        || GetEnvironmentVariableW(L"HTTP_PROXY", proxyBuf, 4) > 0
        || GetEnvironmentVariableW(L"http_proxy", proxyBuf, 4) > 0) {
        SetEnvironmentVariableW(L"NODE_USE_ENV_PROXY", L"1");
    }

    STARTUPINFOW si = {0};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi = {0};
    BOOL ok = CreateProcessW(
        NULL, cmd, NULL, NULL, FALSE,
        CREATE_NO_WINDOW, NULL, exePath, &si, &pi);
    free(cmd);
    if (!ok) {
        fwprintf(stderr, L"QishuiCookieTool: CreateProcess failed (%lu)\n", GetLastError());
        return 5;
    }

    WaitForSingleObject(pi.hProcess, INFINITE);
    DWORD code = 0;
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return (int)code;
}
