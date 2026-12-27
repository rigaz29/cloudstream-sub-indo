version = 1

cloudstream {
    language = "en"
    authors = listOf("ExtremeBoy")
    status = 1
    tvTypes = listOf("Others", "Live", "TvSeries")
    iconUrl = "https://www.google.com/s2/favicons?domain=youtube.com&sz=%size%"
}

dependencies {
    // Matches the NewPipeExtractor version bundled by CloudStream itself.
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.26.3")
}
