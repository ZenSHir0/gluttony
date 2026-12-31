package com.gluttony;

import com.gluttony.core.Extractor;
import com.gluttony.core.ExtractorRegistry;
import com.gluttony.processing.Mp3Encoder;
import com.gluttony.jobs.Jobs;
import com.gluttony.storage.TempStorage;
import com.gluttony.soundcloud.SoundCloudExtractor;
import com.gluttony.media.YtDlpRunner;
import com.gluttony.youtube.YouTubeExtractor;
import com.gluttony.tiktok.TikTokExtractor;
import com.gluttony.tiktok.TikTokPhotos;
import com.gluttony.twitter.TwitterExtractor;
import com.gluttony.twitter.TwitterArchive;
import com.gluttony.instagram.InstagramExtractor;
import com.gluttony.pinterest.PinterestExtractor;
import com.gluttony.core.Format;
import com.gluttony.media.MediaFiles;
import org.springframework.scheduling.annotation.EnableScheduling;
import java.io.IOException;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.system.ApplicationHome;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.util.List;

@SpringBootApplication
@EnableScheduling
public class GluttonyApplication {
    public static void main(String[] args) {
        SpringApplication.run(GluttonyApplication.class, args);
    }

    @Bean
    BundledTool ytDlp(@Value("${gluttony.ytdlp:}") String configured) throws IOException, InterruptedException {
        var home = new ApplicationHome(GluttonyApplication.class);
        var tool = BundledTool.resolve(home.getDir().toPath(), "yt-dlp", configured);
        if (!configured.isBlank() || (home.getSource() != null && home.getSource().isFile())) {
            return tool.checkYtDlp();
        }
        return tool;
    }

    @Bean
    com.gluttony.telegram.SearchWorker searchWorker(BundledTool tool) {
        return new com.gluttony.telegram.SearchWorker(tool.executable());
    }

    @Bean
    YtDlpRunner runner(BundledTool tool) {
        return YtDlpRunner.process(tool.executable().toString());
    }

    @Bean
    SoundCloudExtractor soundCloud(YtDlpRunner runner, Mp3Encoder encoder) {
        return new SoundCloudExtractor(runner, encoder.executable());
    }

    @Bean
    YouTubeExtractor youtube(YtDlpRunner runner, Mp3Encoder encoder) {
        return new YouTubeExtractor(runner, encoder.executable());
    }

    @Bean
    TikTokPhotos tikTokPhotos() {
        return new TikTokPhotos(MediaFiles.http(), TikTokPhotos::redirect);
    }

    @Bean
    TikTokExtractor tiktok(YtDlpRunner runner, Mp3Encoder encoder, TikTokPhotos photos) {
        return new TikTokExtractor(runner, encoder.executable(), photos);
    }

    @Bean
    TwitterExtractor.Posts posts() {
        return TwitterExtractor.Posts.publicPosts();
    }

    @Bean
    TwitterArchive.Transport twitterTransport() {
        return TwitterArchive.http();
    }

    @Bean
    TwitterExtractor twitter(YtDlpRunner runner, Mp3Encoder encoder, TwitterExtractor.Posts posts,
                             TwitterArchive.Transport transport) {
        return new TwitterExtractor(runner, encoder.executable(), posts, new TwitterArchive(transport));
    }

    @Bean
    InstagramExtractor.Transport instagramTransport() {
        return MediaFiles.http()::open;
    }

    @Bean
    InstagramExtractor reels(YtDlpRunner runner, Mp3Encoder encoder, InstagramExtractor.Transport transport) {
        return new InstagramExtractor(runner, encoder.executable(), transport, Format.MP4);
    }

    @Bean
    InstagramExtractor instagramPosts(YtDlpRunner runner, Mp3Encoder encoder, InstagramExtractor.Transport transport) {
        return new InstagramExtractor(runner, encoder.executable(), transport, Format.ZIP);
    }

    @Bean
    PinterestExtractor pinterest() {
        return new PinterestExtractor(MediaFiles.http(), PinterestExtractor::redirect);
    }

    @Bean
    TempStorage storage() throws IOException {
        return new TempStorage();
    }

    @Bean
    Jobs jobs(ExtractorRegistry registry, Mp3Encoder encoder, TempStorage storage,
              @Value("${gluttony.workers}") int workers, @Value("${gluttony.ttl}") Duration ttl) {
        return new Jobs(registry, encoder, storage, workers, ttl);
    }

    @Bean
    ExtractorRegistry registry(List<Extractor> extractors) {
        return new ExtractorRegistry(extractors);
    }

    @Bean
    Mp3Encoder encoder(@Value("${gluttony.ffmpeg:}") String configured) throws IOException, InterruptedException {
        var home = new ApplicationHome(GluttonyApplication.class);
        var tool = BundledTool.resolve(home.getDir().toPath(), "ffmpeg", configured);
        tool.verify("-version");
        return new Mp3Encoder(tool.executable().toString());
    }
}
