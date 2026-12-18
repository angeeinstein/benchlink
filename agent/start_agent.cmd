@echo off
rem Start benchlink-agent on Windows. First run creates a virtual environment.
cd /d "%~dp0"
if not exist .venv\Scripts\python.exe (
    py -3 -m venv .venv || python -m venv .venv
    .venv\Scripts\python.exe -m pip install --upgrade pip
    .venv\Scripts\python.exe -m pip install -r requirements.txt
)
if not exist agent.toml (
    echo agent.toml not found. Save the agent config downloaded from the dashboard here as agent.toml
    rem no parentheses in these messages: inside the if block a ")" would end it
    echo - in the dashboard: Devices, + Add device, Download configuration file - or copy agent.example.toml and edit it.
    pause
    exit /b 1
)
.venv\Scripts\python.exe -m benchlink_agent -c agent.toml %*
