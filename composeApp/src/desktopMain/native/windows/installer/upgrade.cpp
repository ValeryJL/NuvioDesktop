#include <windows.h>
#include <msiquery.h>
#include <cwchar>
#include <vector>
#include <string>

namespace {
constexpr wchar_t productKey[] = L"SOFTWARE\\Valkery\\Nubio";
constexpr wchar_t cleanupPrefix[] = L"RM_RF";

LSTATUS disableCleanup(HKEY product, const wchar_t* version) {
    HKEY key;
    auto result = RegOpenKeyExW(product, version, 0, KEY_QUERY_VALUE | KEY_SET_VALUE | KEY_WOW64_64KEY, &key);
    if (result != ERROR_SUCCESS) return result;

    std::vector<std::wstring> toDelete;
    for (DWORD index = 0; ; ++index) {
        wchar_t name[512];
        DWORD nameLen = ARRAYSIZE(name);
        result = RegEnumValueW(key, index, name, &nameLen, nullptr, nullptr, nullptr, nullptr);
        if (result == ERROR_NO_MORE_ITEMS) {
            result = ERROR_SUCCESS;
            break;
        }
        if (result != ERROR_SUCCESS) {
            RegCloseKey(key);
            return result;
        }
        if (wcsncmp(name, cleanupPrefix, 5) == 0) {
            toDelete.emplace_back(name, nameLen);
        }
    }

    for (const auto& name : toDelete) {
        result = RegDeleteValueW(key, name.c_str());
        if (result != ERROR_SUCCESS && result != ERROR_FILE_NOT_FOUND) {
            RegCloseKey(key);
            return result;
        }
        const auto check = RegQueryValueExW(key, name.c_str(), nullptr, nullptr, nullptr, nullptr);
        if (check != ERROR_FILE_NOT_FOUND) {
            RegCloseKey(key);
            return ERROR_ACCESS_DENIED;
        }
    }
    RegCloseKey(key);
    return ERROR_SUCCESS;
}

LSTATUS disableLegacyCleanup() {
    HKEY product;
    auto result = RegOpenKeyExW(HKEY_LOCAL_MACHINE, productKey, 0, KEY_ENUMERATE_SUB_KEYS | KEY_WOW64_64KEY, &product);
    if (result == ERROR_FILE_NOT_FOUND) return ERROR_SUCCESS;
    if (result != ERROR_SUCCESS) return result;

    for (DWORD index = 0; ; ++index) {
        wchar_t version[256];
        DWORD size = ARRAYSIZE(version);
        result = RegEnumKeyExW(product, index, version, &size, nullptr, nullptr, nullptr, nullptr);
        if (result == ERROR_NO_MORE_ITEMS) {
            result = ERROR_SUCCESS;
            break;
        }
        if (result != ERROR_SUCCESS) break;
        result = disableCleanup(product, version);
        if (result != ERROR_SUCCESS) break;
    }
    RegCloseKey(product);
    return result;
}
}

extern "C" __declspec(dllexport) UINT __stdcall DisableLegacyCleanup(MSIHANDLE install) {
    const auto result = disableLegacyCleanup();
    if (result == ERROR_SUCCESS) return ERROR_SUCCESS;

    PMSIHANDLE message = MsiCreateRecord(1);
    MsiRecordSetStringW(message, 0, L"Setup stopped to protect your files. The previous installation could not be updated safely (Windows error [1]). Please contact support before uninstalling.");
    MsiRecordSetInteger(message, 1, result);
    MsiProcessMessage(install, INSTALLMESSAGE_ERROR, message);
    return ERROR_INSTALL_FAILURE;
}
