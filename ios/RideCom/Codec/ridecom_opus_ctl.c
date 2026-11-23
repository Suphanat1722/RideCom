#include <stdint.h>

extern int opus_encoder_ctl(void *st, int request, ...);

void ridecom_opus_configure_encoder(void *enc, int32_t bitrate_bps, int32_t music_mode) {
    if (!enc) return;
    const int32_t target_bitrate = music_mode ? 40000 : bitrate_bps;
    const int32_t target_signal = music_mode ? 3002 /* OPUS_SIGNAL_MUSIC */ : 3001 /* OPUS_SIGNAL_VOICE */;
    const int32_t target_complexity = music_mode ? 7 : 5;
    opus_encoder_ctl(enc, 4002 /* OPUS_SET_BITRATE_REQUEST */, target_bitrate);
    opus_encoder_ctl(enc, 4010 /* OPUS_SET_COMPLEXITY_REQUEST */, target_complexity);
    opus_encoder_ctl(enc, 4024 /* OPUS_SET_SIGNAL_REQUEST */, target_signal);
    if (music_mode) {
        opus_encoder_ctl(enc, 4004 /* OPUS_SET_MAX_BANDWIDTH_REQUEST */, (int32_t)1103 /* OPUS_BANDWIDTH_WIDEBAND */);
    }
    opus_encoder_ctl(enc, 4012 /* OPUS_SET_INBAND_FEC_REQUEST */, (int32_t)1);
    opus_encoder_ctl(enc, 4014 /* OPUS_SET_PACKET_LOSS_PERC_REQUEST */, (int32_t)20);
    opus_encoder_ctl(enc, 4016 /* OPUS_SET_DTX_REQUEST */, (int32_t)0);
}
