```c++
#include "script.h"
#include <iostream>

void GetCurrentSong()
{
    const char* station =
        AUDIO::GET_PLAYER_RADIO_STATION_NAME();

    int trackTextId =
        AUDIO::GET_AUDIBLE_MUSIC_TRACK_TEXT_ID();

    int trackHash =
        AUDIO::GET_CURRENT_TRACK_SOUND_NAME(station);

    int playTime =
        AUDIO::GET_CURRENT_TRACK_PLAY_TIME(station);

    // Log the values
    std::cout << "Station: " << station << std::endl;
    std::cout << "Track text ID: " << trackTextId << std::endl;
    std::cout << "Track hash: " << trackHash << std::endl;
    std::cout << "Play time: " << playTime << std::endl;
}
```