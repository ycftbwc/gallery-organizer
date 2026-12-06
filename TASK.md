# Introduction

Your task is to create a gallery organizer app. It will use features of Gemini
Free API Tier to know which picture is what. The workflow will be like this:

- User opens the app
- User selects an input directory and a "organised photos" directory they want
- User prompts the AI to categorize automatically or like "Put sky photos inside
  SkyPhotos directory". Both should work. Like user may specify the
  categorization or the ai can decide based on photos itself (if user chooses to
  categorize based on their criteria the ai puts photos not matching anything
  into a other directory)
- User sees the percent of the process
- After everything finishes user accepts (assume everything is alright and
  delete the copies) or rejects (delete the organized ones) the categorization.
- User exits the app

# Features

- It should be very fast and shouldnt use rate limits of free tier much
- API key is from user and the apk doesnt have any personal info

# How to do it

Bring in a Vertex Neon agent as the orchestrator and make it make a Vertex
Hydrogen army to code the app. When everything finishes they will notify you
about the progress.

Compile the apk using github actions on a new repo
