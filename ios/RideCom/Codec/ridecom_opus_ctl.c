#include <stdint.h>

extern int opus_encoder_ctl(void *st, int request, ...);

void ridecom_opus_configure_encoder(void *enc, int32_t bitrate_bps, int32_t music_mode) {
    if (!enc) return;
    const int32_t target_bitrate = music_mode ? 36000 : bitrate_bps;
    const int32_t target_signal = music_mode ? -1000 /* OPUS_AUTO */ : 3001 /* OPUS_SIGNAL_VOICE */;
    const int32_t target_complexity = music_mode ? 6 : 5;
    opus_encoder_ctl(enc, 4002 /* OPUS_SET_BITRATE_REQUEST */, target_bitrate);
    opus_encoder_ctl(enc, 4010 /* OPUS_SET_COMPLEXITY_REQUEST */, target_complexity);
    opus_encoder_ctl(enc, 4024 /* OPUS_SET_SIGNAL_REQUEST */, target_signal);
    opus_encoder_ctl(enc, 4012 /* OPUS_SET_INBAND_FEC_REQUEST */, (int32_t)1);
    opus_encoder_ctl(enc, 4014 /* OPUS_SET_PACKET_LOSS_PERC_REQUEST */, (int32_t)20);
    opus_encoder_ctl(enc, 4016 /* OPUS_SET_DTX_REQUEST */, (int32_t)0);
}
