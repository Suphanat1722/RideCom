#include <netinet/in.h>
#include <stdint.h>
#include <sys/socket.h>

extern int opus_encoder_ctl(void *st, int request, ...);

void ridecom_configure_voice_socket_qos(int fd) {
    if (fd < 0) return;
#ifdef SO_NET_SERVICE_TYPE
#ifdef NET_SERVICE_TYPE_VI
    int svc = NET_SERVICE_TYPE_VI;
#else
    int svc = NET_SERVICE_TYPE_VO;
#endif
    setsockopt(fd, SOL_SOCKET, SO_NET_SERVICE_TYPE, &svc, (socklen_t)sizeof(svc));
#endif
    int tos = 0x88; /* DSCP AF41 (34) / WMM AC_VI */
    setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, (socklen_t)sizeof(tos));
    int buf_sz = 262144;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf_sz, (socklen_t)sizeof(buf_sz));
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf_sz, (socklen_t)sizeof(buf_sz));
}

void ridecom_opus_configure_encoder(void *enc, int32_t bitrate_bps, int32_t music_mode) {
    if (!enc) return;
    if (music_mode) {
        opus_encoder_ctl(enc, 4002 /* OPUS_SET_BITRATE_REQUEST */, (int32_t)44000);
        opus_encoder_ctl(enc, 4010 /* OPUS_SET_COMPLEXITY_REQUEST */, (int32_t)8);
        opus_encoder_ctl(enc, 4024 /* OPUS_SET_SIGNAL_REQUEST */, (int32_t)3002 /* OPUS_SIGNAL_MUSIC */);
        opus_encoder_ctl(enc, 4004 /* OPUS_SET_MAX_BANDWIDTH_REQUEST */, (int32_t)1103 /* OPUS_BANDWIDTH_WIDEBAND */);
        opus_encoder_ctl(enc, 4006 /* OPUS_SET_VBR_REQUEST */, (int32_t)1);
        opus_encoder_ctl(enc, 4012 /* OPUS_SET_INBAND_FEC_REQUEST */, (int32_t)0);
        opus_encoder_ctl(enc, 4014 /* OPUS_SET_PACKET_LOSS_PERC_REQUEST */, (int32_t)0);
    } else {
        opus_encoder_ctl(enc, 4002 /* OPUS_SET_BITRATE_REQUEST */, bitrate_bps);
        opus_encoder_ctl(enc, 4010 /* OPUS_SET_COMPLEXITY_REQUEST */, (int32_t)5);
        opus_encoder_ctl(enc, 4024 /* OPUS_SET_SIGNAL_REQUEST */, (int32_t)3001 /* OPUS_SIGNAL_VOICE */);
        opus_encoder_ctl(enc, 4012 /* OPUS_SET_INBAND_FEC_REQUEST */, (int32_t)1);
        opus_encoder_ctl(enc, 4014 /* OPUS_SET_PACKET_LOSS_PERC_REQUEST */, (int32_t)20);
    }
    opus_encoder_ctl(enc, 4016 /* OPUS_SET_DTX_REQUEST */, (int32_t)0);
}
