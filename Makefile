# Targets:
#   make / make module - build the patched apk + assemble the Magisk module zip
#   make module-debug  - build the ad-removal module plus user-CA trust (for MITM proxying)
#   make patch         - build the patch bundle (.rvp) only
#   make lint          - report Kotlin style/lint issues (ktlint)
#   make format        - auto-fix style issues ktlint can fix in place
#   make clean         - gradle clean + remove the patched apk, CLI temp files and staged base.apk

# ---- Configuration -----------------------------------------------------------

# ReVanced CLI. Pinned to the version that matches revanced-patcher 22 (a mismatch
# fails to load the .rvp with NoClassDefFoundError: BytecodePatch). Fetched into the
# gitignored .tools/ cache on first run; override CLI=... to use your own jar.
CLI_VERSION ?= 6.0.0
CLI         ?= .tools/revanced-cli-$(CLI_VERSION)-all.jar
CLI_URL     ?= https://github.com/ReVanced/revanced-cli/releases/download/v$(CLI_VERSION)/revanced-cli-$(CLI_VERSION)-all.jar

# The built patch bundle. Its version is owned by gradle.properties (managed by
# semantic-release), so derive the filename from there rather than hard-coding it.
VERSION ?= $(shell sed -n 's/^version *= *//p' gradle.properties)
RVP     ?= patches/build/libs/patches-$(VERSION).rvp

# Path to the Google Maps APK to patch. REQUIRED - there is no default; supply your
# own apk (we cannot redistribute Google's). E.g. make module APK=new_maps.apk
APK     ?=
OUT     ?= maps_patched.apk
# Base name of OUT (e.g. "maps_patched"), used to derive the paths `clean` removes:
# the patched apk(s) ($(OUT_BASE).*) and the ReVanced CLI scratch dir.
OUT_BASE := $(basename $(OUT))

GRADLEW ?= ./gradlew
JAVA    ?= java

# Patch names (must match the "name" in each *.kt exactly).
PATCH_SEARCH ?= Remove sponsored search results
PATCH_MITM   ?= Allow user certificates

MODULE_DIR ?= magisk_module
MODULE_ZIP ?= maps-patch-module.zip

# ---- Targets -----------------------------------------------------------------

.DEFAULT_GOAL := module

# Remove a target file if its recipe fails (e.g. a partial CLI download), so the
# next run re-fetches it instead of trusting a truncated jar.
.DELETE_ON_ERROR:

.PHONY: patch clean lint format module module-debug require-apk

# Build the patch bundle (.rvp).
patch:
	$(GRADLEW) build

# Fail early unless APK is set to an existing file. Required by the patch targets.
require-apk:
	@if [ -z "$(APK)" ]; then \
		echo "Error: APK is not set. Supply the Google Maps apk to patch, e.g.:" >&2; \
		echo "  make $(firstword $(MAKECMDGOALS) module) APK=/path/to/maps.apk" >&2; \
		exit 1; \
	fi
	@if [ ! -f "$(APK)" ]; then \
		echo "Error: APK '$(APK)' does not exist." >&2; \
		exit 1; \
	fi

# Remove build outputs: gradle's build/, the patched apk(s), the ReVanced CLI scratch
# directory, and the base.apk staged into the module. The module source files
# (module.prop / service.sh / remount.sh) and the built module zip are kept.
clean:
	$(GRADLEW) clean
	rm -f $(OUT_BASE).*
	rm -rf $(OUT_BASE)-temporary-files
	rm -f $(MODULE_DIR)/base.apk

# Report Kotlin style/lint issues (ktlint). Does not fail the build (ignoreFailures
# is set in patches/build.gradle.kts); this target just prints violations. This is
# the same linter ReVanced's upstream CI enforces, so run it before proposing a PR.
lint:
	$(GRADLEW) ktlintCheck

# Auto-fix the style issues ktlint can fix in place.
format:
	$(GRADLEW) ktlintFormat

# Fetch the pinned ReVanced CLI into the gitignored cache on first use.
$(CLI):
	mkdir -p $(dir $@)
	curl -fL -o $@ $(CLI_URL)

# Build the patched apk (ad-removal set) and assemble it into the Magisk module zip.
# The mounted apk's own signature is irrelevant; PackageManager uses the stock cached
# one, which keeps microG/GMS auth working.
module: require-apk patch $(CLI)
	$(JAVA) -jar $(CLI) patch $(APK) -b -p $(RVP) --exclusive -e "$(PATCH_SEARCH)" -o $(OUT)
	cp $(OUT) $(MODULE_DIR)/base.apk
	rm -f $(MODULE_ZIP)
	cd $(MODULE_DIR) && zip -r ../$(MODULE_ZIP) module.prop service.sh remount.sh base.apk

# Diagnostic module: the full ad-removal set PLUS user-CA trust so the app can be
# MITM-proxied (e.g. with BurpSuite) to inspect its traffic.
# Do NOT use as a daily driver - trusting user CAs weakens TLS.
module-debug: require-apk patch $(CLI)
	$(JAVA) -jar $(CLI) patch $(APK) -p $(RVP) --exclusive \
	-e "$(PATCH_SEARCH)" -e "$(PATCH_MITM)" -o $(OUT)
	cp $(OUT) $(MODULE_DIR)/base.apk
	rm -f $(MODULE_ZIP)
	cd $(MODULE_DIR) && zip -r ../$(MODULE_ZIP) module.prop service.sh remount.sh base.apk
