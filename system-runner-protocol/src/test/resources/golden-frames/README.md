# golden-frames

The target runner's wire frames, one JSON file per frame variant, written from
`GoldenFramesTest`'s catalog (`./mvnw -pl system-runner-protocol test
-Dtest=GoldenFramesTest -Dgolden.update=true`). They are a copy of
qits-system-golib's `protocol/goldenframes/frames/`, which the Go codec is tested
against: the two copies must stay identical, so copy every change there in the
same campaign.
