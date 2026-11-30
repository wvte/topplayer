; Installer for the Windows app (Inno Setup 6). Installs for the current user (no administrator needed), adds a start
; menu entry and, if wanted, a desktop shortcut. Your playlists and settings live in %APPDATA%\Topplayer and stay when
; the app is updated or removed.
; iscc /DAppVersion=1.0.0 /DSourceDir=...\Topplayer /DOutDir=... topplayer.iss

#ifndef AppVersion
  #define AppVersion "1.0.0"
#endif

[Setup]
AppId={{6F1E3B2A-7C44-4E8B-9A51-2D7F0C3B9E11}
AppName=Topplayer
AppVersion={#AppVersion}
AppPublisher=Topplayer
DefaultDirName={autopf}\Topplayer
DefaultGroupName=Topplayer
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
OutputDir={#OutDir}
OutputBaseFilename=Topplayer-Windows-Setup
SetupIconFile={#IconFile}
UninstallDisplayIcon={app}\Topplayer.exe
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
CloseApplications=yes

[Languages]
Name: "nl"; MessagesFile: "compiler:Languages\Dutch.isl"
Name: "en"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\Topplayer"; Filename: "{app}\Topplayer.exe"
Name: "{autodesktop}\Topplayer"; Filename: "{app}\Topplayer.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\Topplayer.exe"; Description: "{cm:LaunchProgram,Topplayer}"; Flags: nowait postinstall skipifsilent
