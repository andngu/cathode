.PHONY: build test gateway-test android-test

build:
	blood pkg fetch --frozen
	mkdir -p build
	blood build cathode.main -o build/cathode

gateway-test: build
	blood check
	blood test
	uv run --no-project --with pytest --with pytest-asyncio --with androidtvremote2==0.3.3 --with cryptography --with aiohttp --with pillow python -m pytest -q -o asyncio_mode=auto tests/test_remote.py

test: gateway-test

android-test:
	cd android && ./gradlew testDebugUnitTest assembleRelease lintDebug
