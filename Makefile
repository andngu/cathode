.PHONY: build test sidecar-test gateway-test android-test

build:
	blood pkg fetch --frozen
	mkdir -p build
	blood build cathode.main -o build/cathode

gateway-test: build
	blood check
	blood test
	python3 tests/test_gateway.py -v
	PYTHONPATH=sidecar uv run --no-project --with "./sidecar[dev]" --with mcp==1.30.0 python -m pytest -q -c sidecar/pyproject.toml tests/test_stack.py tests/test_remote.py

sidecar-test:
	cd sidecar && uv run --no-project --with '.[dev]' python -m pytest -q

test: gateway-test sidecar-test

android-test:
	cd android && ./gradlew testDebugUnitTest assembleDebug lintDebug
