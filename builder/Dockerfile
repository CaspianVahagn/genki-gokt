# genki-builder: the image the Sentinel builds agents in (docs/spec/05-agent-builds.md, P5-01).
#
#   builder/build-image.sh            builds genki-builder:<gokt version> (copies the host's gokt binary into the build context)
#
# Contents: Go (golang:1.27, which also has git and CA certificates) and the `gokt` binary. The JDK 25 and the gokt jars (about 1 GB)
# are not in the image: the first `gokt --yes --plain doctor` downloads them into $HOME, which the Sentinel puts on the named volume
# genki-gokt-cache. The Go module cache is the named volume genki-gomod.
#
# The Sentinel runs the container as its own uid:gid (never root), so that nothing below $GENKI_HOME ends up root-owned. A new named
# volume takes ownership and mode of the image directory it is mounted on: /cache/home and /cache/gomod are created world-writable
# (1777) here for that reason, an empty volume would be root-owned and not writable for a non-root user.
FROM golang:1.27

COPY gokt /usr/local/bin/gokt

ENV HOME=/cache/home \
    GOMODCACHE=/cache/gomod \
    GOFLAGS=-buildvcs=false \
    GOTOOLCHAIN=local \
    GOPATH=/cache/gopath \
    CGO_ENABLED=0

RUN chmod 0755 /usr/local/bin/gokt \
    && mkdir -p -m 1777 /cache/home /cache/gomod /cache/gopath /work \
    && chmod 1777 /work

WORKDIR /work
CMD ["gokt", "--version"]
